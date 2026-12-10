import {
  unacceptedAccountCleanupCondition,
  unacceptedProviderCleanupCondition,
} from "./unstarted-run-cleanup";
import type { RunnerCancellationMode } from "@okouai/api-contracts/contracts/runners";
import { captureBillingRunTerminalSql } from "@okouai/db/operations/billing-run-lifecycle";
import { upsertLastThreadRunMetaSql } from "@okouai/db/operations/last-thread-run-meta";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import {
  normalizeRunFailureReason,
  type RunFailureReasonToken,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { billingRunAttribution } from "@okouai/db/runtime/billing-run-attribution";
import { agentRunConnectorDiagnosticRegistrations } from "@okouai/db/schema/agent-run-connector-diagnostic-registration";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { modelProviders } from "@okouai/db/schema/model-provider";
import { command } from "ccstate";
import { alias, PgDialect, QueryBuilder } from "drizzle-orm/pg-core";
import {
  and,
  count,
  gte,
  eq,
  exists,
  lt,
  inArray,
  isNotNull,
  isNull,
  notInArray,
  or,
  sql,
  type SQL,
  type SQLWrapper,
} from "drizzle-orm";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { notFound, runNotCancellable } from "../../lib/error";
import { now, nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import {
  recordRunCompletionSnapshot,
  recordRunCompletionSnapshots,
  type RunCompletionSnapshot,
} from "./run-context-snapshot.service";

export interface CancelRunResult {
  readonly apiStartTime: number;
  readonly runId: string;
  readonly previousStatus: string;
  readonly userId: string;
  readonly orgId: string;
  readonly sandboxId: string | null;
  readonly runnerGroup: string | null;
  readonly chatThreadId: string | null;
  readonly cancellationRecoveryCompleted: boolean | null;
  readonly runnerCancellationMode: RunnerCancellationMode | null;
  readonly runnerCancellationChanged: boolean;
  readonly alreadyCancelled: boolean;
}

export interface CancelRunArgs {
  readonly runId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly runnerCancellationMode: RunnerCancellationMode;
  readonly userRequested?: true;
  /** Cleanup retries must not turn an already-cancelled Run into a new hard request. */
  readonly preserveExistingCancellation?: true;
  readonly apiStartTime?: number;
}

type LockedCancellationRun = Pick<
  typeof agentRuns.$inferSelect,
  | "id"
  | "status"
  | "userId"
  | "orgId"
  | "sandboxId"
  | "runnerGroup"
  | "chatThreadId"
  | "cancellationRecoveryCompleted"
>;

/** Build only result values; this helper has no capabilities. */
function cancellationResult(
  run: LockedCancellationRun,
  apiStartTime: number,
  runnerCancellationMode: RunnerCancellationMode | null,
  runnerCancellationChanged: boolean,
  alreadyCancelled: boolean,
): CancelRunResult {
  return {
    apiStartTime,
    runId: run.id,
    previousStatus: run.status,
    userId: run.userId,
    orgId: run.orgId,
    sandboxId: run.sandboxId,
    runnerGroup: run.runnerGroup,
    chatThreadId: run.chatThreadId,
    cancellationRecoveryCompleted: run.cancellationRecoveryCompleted,
    runnerCancellationMode,
    runnerCancellationChanged,
    alreadyCancelled,
  };
}

const lockedCancellationRunFields = {
  id: agentRuns.id,
  status: agentRuns.status,
  userId: agentRuns.userId,
  orgId: agentRuns.orgId,
  sandboxId: agentRuns.sandboxId,
  runnerGroup: agentRuns.runnerGroup,
  runnerCancellationMode: agentRuns.runnerCancellationMode,
  chatThreadId: agentRuns.chatThreadId,
  cancellationRecoveryCompleted: agentRuns.cancellationRecoveryCompleted,
} as const;

const ACTIVE_STATUSES = ["pending", "running"] as const;
type ActiveStatus = (typeof ACTIVE_STATUSES)[number];

function isActiveStatus(status: string): status is ActiveStatus {
  return (ACTIVE_STATUSES as readonly string[]).includes(status);
}

const runCompletionFields = {
  runId: agentRuns.id,
  orgId: agentRuns.orgId,
  userId: agentRuns.userId,
  chatThreadId: agentRuns.chatThreadId,
  failureReason: agentRuns.failureReason,
  sessionId: agentRuns.frameworkSessionId,
  framework: sql`${agentRuns.launchSnapshot}->>'framework'`
    .mapWith(nullableDriverValueDecoder(pgTextDecoder))
    .as("launch_framework"),
  triggerSource: agentRuns.triggerSource,
  modelProvider: agentRuns.modelProvider,
  modelRuntimeProvider: agentRuns.modelRuntimeProvider,
  modelRuntimeModel: agentRuns.modelRuntimeModel,
  selectedModel: agentRuns.selectedModel,
  runnerHostname: agentRuns.runnerHostname,
  runnerId: agentRuns.runnerId,
  runnerHeartbeatGeneration: agentRuns.runnerHeartbeatGeneration,
  sandboxStartupPath: agentRuns.sandboxStartupPath,
  startedAt: agentRuns.startedAt,
} as const;

type RunCompletionMetadata = Omit<RunCompletionSnapshot, "status">;

function recordCommittedRunTransition(
  completion: RunCompletionMetadata | null | undefined,
  status: "failed" | "cancelled" | "timeout",
  completedAt: Date,
): void {
  if (completion) {
    recordRunCompletionSnapshot({ ...completion, status }, completedAt);
  }
}

const cancelledRunFields = Object.freeze({
  ...runCompletionFields,
  runnerGroup: agentRuns.runnerGroup,
  modelProviderId: agentRuns.modelProviderId,
  runnerCancellationMode: agentRuns.runnerCancellationMode,
  cancellationRecoveryCompleted: agentRuns.cancellationRecoveryCompleted,
});

function cancellationOwnerCondition(
  runId: string,
  owner: Pick<CancelRunArgs, "userId" | "orgId" | "userRequested">,
) {
  return and(
    eq(agentRuns.id, runId),
    eq(agentRuns.userId, owner.userId),
    eq(agentRuns.orgId, owner.orgId),
    owner.userRequested
      ? sql`${agentRuns.triggerSource} IS DISTINCT FROM 'proactive'`
      : undefined,
  );
}

const cancellationLockedRows = alias(agentRuns, "cancellation_locked_run");
const cancellationTerminalRows = alias(agentRuns, "cancellation_terminal_runs");

function cancellationTerminalValues(
  apiStartTime: number,
  mode: RunnerCancellationMode,
) {
  return {
    status: "cancelled" as const,
    failureReason: null,
    completedAt: new Date(apiStartTime),
    runnerCancellationMode: sql`CASE WHEN ${isNull(cancellationLockedRows.cancellationRecoveryCompleted)} THEN 'hard' ELSE ${mode} END`,
  };
}

function cancellationTerminalCondition() {
  // Use the locking CTE's returned state. A target-status predicate can discard
  // an older snapshot tuple before EvalPlanQual visits its updated version.
  return and(
    eq(agentRuns.id, cancellationLockedRows.id),
    inArray(cancellationLockedRows.status, ["pending", "running"]),
  );
}

function cancellationHardUpgradeCondition(
  args: Pick<
    CancelRunArgs,
    "preserveExistingCancellation" | "runnerCancellationMode"
  >,
) {
  return and(
    eq(agentRuns.id, cancellationLockedRows.id),
    eq(cancellationLockedRows.status, "cancelled"),
    !args.preserveExistingCancellation && args.runnerCancellationMode === "hard"
      ? or(
          isNull(cancellationLockedRows.runnerCancellationMode),
          notInArray(cancellationLockedRows.runnerCancellationMode, ["hard"]),
        )
      : sql`false`,
  );
}

function cancellationAccountCleanupCondition() {
  const query = new QueryBuilder();
  return and(
    isNotNull(modelProviderAccounts.disconnectedAt),
    gte(
      query.select({ count: count() }).from(sql`cancellation_run_billing`),
      0,
    ),
    gte(
      query
        .select({ count: count() })
        .from(sql`cancellation_last_thread_run_meta`),
      0,
    ),
    gte(
      query
        .select({ count: count() })
        .from(sql`cancellation_removed_diagnostics`),
      0,
    ),
    sql`EXISTS (
    SELECT 1 FROM cancellation_terminal_runs
    WHERE cancellation_terminal_runs.model_provider_id = ${modelProviderAccounts.id}
      AND cancellation_terminal_runs.org_id = ${modelProviderAccounts.orgId}
      AND cancellation_terminal_runs.user_id = ${modelProviderAccounts.userId}
  ) AND NOT EXISTS (
    SELECT 1 FROM ${agentRuns}
    WHERE ${eq(agentRuns.modelProviderId, modelProviderAccounts.id)}
      AND ${eq(agentRuns.orgId, modelProviderAccounts.orgId)}
      AND ${eq(agentRuns.userId, modelProviderAccounts.userId)}
      AND ${agentRuns.status} IN ('pending', 'running')
      AND NOT EXISTS (
        SELECT 1 FROM cancellation_terminal_runs
        WHERE cancellation_terminal_runs.id = ${agentRuns.id}
      )
  )`,
  );
}

function cancellationProviderCleanupCondition() {
  return sql`${modelProviders.id} IN (
    SELECT model_provider_id FROM cancellation_removed_accounts
  ) AND NOT EXISTS (
    SELECT 1 FROM ${modelProviderAccounts}
    WHERE ${eq(modelProviderAccounts.modelProviderId, modelProviders.id)}
      AND NOT EXISTS (
        SELECT 1 FROM cancellation_removed_accounts
        WHERE cancellation_removed_accounts.id = ${modelProviderAccounts.id}
      )
  )`;
}

function cancellationSlotReleaseCondition() {
  const query = new QueryBuilder();
  return and(
    inArray(
      activeAgentRuns.runId,
      query
        .select({
          id: sql`${cancellationTerminalRows.id}`.mapWith(agentRuns.id),
        })
        .from(sql`cancellation_terminal_runs`)
        .where(isNull(cancellationTerminalRows.startedAt)),
    ),
    gte(
      query.select({ count: count() }).from(sql`cancellation_run_billing`),
      0,
    ),
    gte(
      query
        .select({ count: count() })
        .from(sql`cancellation_last_thread_run_meta`),
      0,
    ),
    gte(
      query
        .select({ count: count() })
        .from(sql`cancellation_removed_diagnostics`),
      0,
    ),
    gte(
      query
        .select({ count: count() })
        .from(sql`cancellation_removed_providers`),
      0,
    ),
  );
}

type CommittedCancellationRow = LockedCancellationRun & {
  readonly runnerCancellationMode: RunnerCancellationMode | null;
  readonly completion: RunCompletionMetadata | null;
  readonly upgradedRunId: string | null;
  readonly releasedOrgId: string | null;
};

function committedCancellationResult(
  run: CommittedCancellationRow | undefined,
  args: CancelRunArgs,
  apiStartTime: number,
) {
  if (!run) {
    return notFound(`No such run: '${args.runId}'`);
  }
  if (run.status === "cancelled") {
    const changed = run.upgradedRunId !== null;
    return cancellationResult(
      run,
      apiStartTime,
      changed ? "hard" : run.runnerCancellationMode,
      changed,
      true,
    );
  }
  if (!isActiveStatus(run.status)) {
    return runNotCancellable(
      `Run cannot be cancelled: current status is '${run.status}'`,
    );
  }
  if (run.completion === null) {
    throw new Error("Locked cancellable run was not updated");
  }
  const mode =
    run.cancellationRecoveryCompleted === null
      ? "hard"
      : args.runnerCancellationMode;
  return cancellationResult(run, apiStartTime, mode, true, false);
}

function cancellationRetainedSlotsSql() {
  return new PgDialect().buildUpdateQuery({
    table: activeAgentRuns,
    set: {
      status: sql.param("cancelled", activeAgentRuns.status),
      runnerCancellationMode: sql`cancellation_terminal_runs.runner_cancellation_mode`,
      cancellationRecoveryCompleted: sql`cancellation_terminal_runs.cancellation_recovery_completed`,
    },
    from: sql`cancellation_terminal_runs`,
    joins: [],
    where: and(
      eq(activeAgentRuns.runId, sql`cancellation_terminal_runs.id`),
      sql`cancellation_terminal_runs.started_at IS NOT NULL`,
    ),
    returning: [{ path: ["runId"], field: activeAgentRuns.runId }],
  });
}

function cancellationUpgradedSlotsSql() {
  return new PgDialect().buildUpdateQuery({
    table: activeAgentRuns,
    set: {
      status: sql.param("cancelled", activeAgentRuns.status),
      runnerCancellationMode: sql.param(
        "hard",
        activeAgentRuns.runnerCancellationMode,
      ),
      cancellationRecoveryCompleted: sql`cancellation_hard_upgrade.cancellation_recovery_completed`,
    },
    from: sql`cancellation_hard_upgrade`,
    joins: [],
    where: eq(activeAgentRuns.runId, sql`cancellation_hard_upgrade.id`),
    returning: [{ path: ["runId"], field: activeAgentRuns.runId }],
  });
}

function cancellationUpgradedSlotValues(hardUpgrade: {
  readonly cancellationRecoveryCompleted: SQLWrapper;
}) {
  return {
    status: "cancelled" as const,
    runnerCancellationMode: "hard" as const,
    cancellationRecoveryCompleted: sql`${hardUpgrade.cancellationRecoveryCompleted}`,
  };
}

function cancellationTerminalIdsQuery() {
  return new QueryBuilder()
    .select({ id: sql`${cancellationTerminalRows.id}`.mapWith(agentRuns.id) })
    .from(sql`cancellation_terminal_runs`);
}

function cancellationLockedRunSelectQuery(args: CancelRunArgs) {
  return new QueryBuilder()
    .select(lockedCancellationRunFields)
    .from(agentRuns)
    .where(cancellationOwnerCondition(args.runId.toLowerCase(), args))
    .for("update");
}

/** The original tenant-scoped Run lock classifies current state, followed by
 * one atomic terminal/billing/cleanup/slot statement. Started slots remain
 * held. The entry's existing post-commit abort and scheduling order is retained. */
export const commitRunCancellation$ = command(
  async ({ set }, args: CancelRunArgs, signal: AbortSignal) => {
    const apiStartTime = args.apiStartTime ?? now();
    const writeDb = set(writeDb$);
    const locked = writeDb
      .$with("cancellation_locked_run")
      .as(cancellationLockedRunSelectQuery(args));
    const terminal = writeDb.$with("cancellation_terminal_runs").as(
      writeDb
        .update(agentRuns)
        .set(
          cancellationTerminalValues(apiStartTime, args.runnerCancellationMode),
        )
        .from(locked)
        .where(cancellationTerminalCondition())
        .returning({ ...cancelledRunFields }),
    );
    const hardUpgrade = writeDb.$with("cancellation_hard_upgrade").as(
      writeDb
        .update(agentRuns)
        .set({ runnerCancellationMode: "hard" })
        .from(locked)
        .where(cancellationHardUpgradeCondition(args))
        .returning({
          id: agentRuns.id,
          cancellationRecoveryCompleted:
            agentRuns.cancellationRecoveryCompleted,
        }),
    );
    const terminalIds = cancellationTerminalIdsQuery();
    const completedAt = new Date(apiStartTime);
    const billing = writeDb
      .$with("cancellation_run_billing", { runId: billingRunAttribution.runId })
      .as(
        captureBillingRunTerminalSql({
          condition: inArray(agentRuns.id, terminalIds),
          status: "cancelled",
          completedAt,
        }),
      );
    const lastThreadMeta = writeDb
      .$with("cancellation_last_thread_run_meta", {})
      .as(
        upsertLastThreadRunMetaSql({
          condition: inArray(agentRuns.id, terminalIds),
          completedAt,
        }),
      );
    const diagnostics = writeDb
      .$with("cancellation_removed_diagnostics")
      .as(
        writeDb
          .delete(agentRunConnectorDiagnosticRegistrations)
          .where(
            inArray(
              agentRunConnectorDiagnosticRegistrations.runId,
              terminalIds,
            ),
          )
          .returning({ runId: agentRunConnectorDiagnosticRegistrations.runId }),
      );
    const accounts = writeDb.$with("cancellation_removed_accounts").as(
      writeDb
        .delete(modelProviderAccounts)
        .where(cancellationAccountCleanupCondition())
        .returning({
          id: modelProviderAccounts.id,
          modelProviderId: modelProviderAccounts.modelProviderId,
        }),
    );
    const providers = writeDb
      .$with("cancellation_removed_providers")
      .as(
        writeDb
          .delete(modelProviders)
          .where(cancellationProviderCleanupCondition())
          .returning({ id: modelProviders.id }),
      );
    const retainedSlots = writeDb
      .$with("cancellation_retained_slots", {})
      .as(cancellationRetainedSlotsSql());
    const upgradedSlots = writeDb
      .$with("cancellation_upgraded_slots", {})
      .as(cancellationUpgradedSlotsSql());
    const released = writeDb.$with("cancellation_released_slots").as(
      writeDb
        .delete(activeAgentRuns)
        .where(cancellationSlotReleaseCondition())
        .returning({
          runId: activeAgentRuns.runId,
          orgId: activeAgentRuns.orgId,
        }),
    );
    const [run] = await writeDb
      .with(
        locked,
        terminal,
        hardUpgrade,
        billing,
        lastThreadMeta,
        diagnostics,
        accounts,
        providers,
        retainedSlots,
        upgradedSlots,
        released,
      )
      .select({
        ...locked._.selectedFields,
        completion: terminal._.selectedFields,
        upgradedRunId: hardUpgrade.id,
        releasedOrgId: released.orgId,
      })
      .from(locked)
      .leftJoin(terminal, eq(terminal.runId, locked.id))
      .leftJoin(hardUpgrade, eq(hardUpgrade.id, locked.id))
      .leftJoin(released, eq(released.runId, locked.id));
    signal.throwIfAborted();
    recordCommittedRunTransition(run?.completion, "cancelled", completedAt);
    const result = committedCancellationResult(run, args, apiStartTime);
    // Only committed slot releases schedule picks, before other side effects.
    const releasedSlots =
      run === undefined || run.releasedOrgId === null
        ? []
        : [{ runId: run.id, orgId: run.releasedOrgId }];
    return { result, releasedSlots };
  },
);

const unacceptedTerminalFields = {
  ...runCompletionFields,
  modelProviderId: agentRuns.modelProviderId,
  status: agentRuns.status,
} as const;

interface UnacceptedRunFailure {
  readonly runId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly owner: UnacceptedRunOwner | null;
  readonly failureReason?: RunFailureReasonToken;
}

function unacceptedRunValues(args: UnacceptedRunFailure, completedAt: Date) {
  return {
    status: sql`CASE WHEN ${agentRuns.status} = 'cancelled' THEN 'cancelled' ELSE 'failed' END`,
    completedAt: sql`COALESCE(${agentRuns.completedAt},${sql.param(completedAt, agentRuns.completedAt)})`,
    failureReason: sql`CASE WHEN ${agentRuns.status} = 'cancelled' THEN NULL ELSE ${normalizeRunFailureReason(args.failureReason)} END`,
    // A preselected but definitely unaccepted process has no finalizer.
    cancellationRecoveryCompleted: true,
  };
}

function unacceptedRunCondition(args: UnacceptedRunFailure) {
  return and(
    eq(agentRuns.id, args.runId),
    eq(agentRuns.userId, args.userId),
    eq(agentRuns.orgId, args.orgId),
    or(
      inArray(agentRuns.status, ["pending", "running"]),
      and(
        eq(agentRuns.status, "cancelled"),
        eq(agentRuns.cancellationRecoveryCompleted, false),
      ),
    ),
    args.owner
      ? and(
          eq(agentRuns.runnerId, args.owner.runnerId),
          eq(
            agentRuns.runnerHeartbeatGeneration,
            args.owner.heartbeatGeneration,
          ),
        )
      : and(
          isNull(agentRuns.runnerId),
          isNull(agentRuns.runnerHeartbeatGeneration),
        ),
  );
}

function unacceptedBillingSql(
  status: "failed" | "cancelled",
  completedAt: Date,
) {
  return captureBillingRunTerminalSql({
    condition: sql`${agentRuns.id} IN (SELECT id FROM unaccepted_terminal_runs WHERE status = ${status})`,
    status,
    completedAt,
  });
}

/** Only the in-memory sender that proved non-acceptance may release this owner. */
export interface UnacceptedRunOwner {
  readonly runnerId: string;
  readonly heartbeatGeneration: number;
}

export const failUnacceptedRun$ = command(
  async ({ set }, args: UnacceptedRunFailure, signal: AbortSignal) => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const completedAt = nowDate();
    const terminal = db
      .$with("unaccepted_terminal_runs")
      .as(
        db
          .update(agentRuns)
          .set(unacceptedRunValues(args, completedAt))
          .where(unacceptedRunCondition(args))
          .returning(unacceptedTerminalFields),
      );
    const terminalRunIds = db.select({ id: terminal.runId }).from(terminal);
    // The two disjoint outcomes preserve a concurrent user cancellation.
    const failedBilling = db
      .$with("unaccepted_failed_billing", {
        runId: billingRunAttribution.runId,
      })
      .as(unacceptedBillingSql("failed", completedAt));
    const cancelledBilling = db
      .$with("unaccepted_cancelled_billing", {
        runId: billingRunAttribution.runId,
      })
      .as(unacceptedBillingSql("cancelled", completedAt));
    const billing = db.$with("unaccepted_run_billing").as(
      db
        .select({ runId: failedBilling.runId })
        .from(failedBilling)
        .unionAll(
          db.select({ runId: cancelledBilling.runId }).from(cancelledBilling),
        ),
    );
    const lastThreadMeta = db.$with("unaccepted_last_thread_run_meta", {}).as(
      upsertLastThreadRunMetaSql({
        condition: inArray(agentRuns.id, terminalRunIds),
        completedAt,
      }),
    );
    const diagnostics = db
      .$with("unaccepted_removed_diagnostics")
      .as(
        db
          .delete(agentRunConnectorDiagnosticRegistrations)
          .where(
            inArray(
              agentRunConnectorDiagnosticRegistrations.runId,
              terminalRunIds,
            ),
          )
          .returning({ runId: agentRunConnectorDiagnosticRegistrations.runId }),
      );
    const accounts = db.$with("unaccepted_removed_accounts").as(
      db
        .delete(modelProviderAccounts)
        .where(unacceptedAccountCleanupCondition())
        .returning({
          id: modelProviderAccounts.id,
          modelProviderId: modelProviderAccounts.modelProviderId,
        }),
    );
    const providers = db
      .$with("unaccepted_removed_providers")
      .as(
        db
          .delete(modelProviders)
          .where(unacceptedProviderCleanupCondition())
          .returning({ id: modelProviders.id }),
      );
    const released = db.$with("unaccepted_released_slots").as(
      db
        .delete(activeAgentRuns)
        .where(
          and(
            inArray(activeAgentRuns.runId, terminalRunIds),
            gte(db.select({ count: count() }).from(billing), 0),
            gte(
              sql`(SELECT ${count()} FROM unaccepted_last_thread_run_meta)`,
              0,
            ),
            gte(db.select({ count: count() }).from(diagnostics), 0),
            gte(db.select({ count: count() }).from(providers), 0),
          ),
        )
        .returning({
          runId: activeAgentRuns.runId,
          orgId: activeAgentRuns.orgId,
        }),
    );
    const [row] = await db
      .with(
        terminal,
        failedBilling,
        cancelledBilling,
        billing,
        lastThreadMeta,
        diagnostics,
        accounts,
        providers,
        released,
      )
      .select({
        completion: terminal._.selectedFields,
        releasedOrgId: released.orgId,
      })
      .from(terminal)
      .leftJoin(released, eq(released.runId, terminal.runId));
    signal.throwIfAborted();
    // The cancelled branch repairs a previous terminal transition.
    if (row?.completion.status === "failed") {
      recordCommittedRunTransition(row.completion, "failed", completedAt);
    }
    if (!row) {
      return null;
    }
    const { completion, releasedOrgId } = row;
    const { runId, orgId, userId, status, failureReason } = completion;
    return {
      runId,
      orgId,
      userId,
      status,
      failureReason,
      releasedOrgId,
      releasedSlots:
        releasedOrgId === null ? [] : [{ runId, orgId: releasedOrgId }],
    };
  },
);

export interface ReleasedRunSlot {
  readonly runId: string;
  readonly orgId: string;
}

/**
 * Pure description of the active rows to release and the freed-slot result.
 * Each caller executes it on its own database or existing transaction. Schedule
 * `scheduleReleasedSlotPicks$` after commit, before any other side effect.
 * The row is the per-thread active-run lock, so a concurrent launch may wait
 * on this uncommitted DELETE while holding other locks. When called inside a
 * transaction, this MUST be its last statement. `condition` narrows the release
 * to rows that still match it at delete time.
 */
export function runSlotReleasePlan(runIds: readonly string[], condition?: SQL) {
  if (runIds.length === 0) {
    return null;
  }
  return {
    from: activeAgentRuns,
    where: and(inArray(activeAgentRuns.runId, [...runIds]), condition),
    returning: {
      runId: activeAgentRuns.runId,
      orgId: activeAgentRuns.orgId,
    },
  };
}

export type DeletedOwner =
  | { readonly kind: "user"; readonly userId: string }
  | { readonly kind: "organization"; readonly orgId: string };

/** Clerk deletion stops runtime work without erasing credentials or history.
 * This owner-scoped statement commits terminal cancellation, transient diagnostic cleanup, and all held slots together, including started
 * runs. Only committed releases schedule picks; notification stays with Clerk.
 */
export const commitClerkDeletedOwnerRuns$ = command(
  async ({ set }, owner: DeletedOwner, signal: AbortSignal) => {
    const db = set(writeDb$);
    const runScope =
      owner.kind === "user"
        ? eq(agentRuns.userId, owner.userId)
        : eq(agentRuns.orgId, owner.orgId);
    const completedAt = nowDate();
    const cancelled = db.$with("clerk_stopped_runs").as(
      db
        .update(agentRuns)
        .set({
          status: "cancelled",
          completedAt,
          failureReason: null,
          runnerCancellationMode: "hard",
        })
        .where(and(runScope, inArray(agentRuns.status, ["pending", "running"])))
        .returning({ ...cancelledRunFields }),
    );
    const capturedBilling = db.$with("clerk_captured_run_billing", {}).as(
      captureBillingRunTerminalSql({
        condition: inArray(
          agentRuns.id,
          db.select({ runId: cancelled.runId }).from(cancelled),
        ),
        status: "cancelled",
        completedAt,
      }),
    );
    const lastThreadMeta = db.$with("clerk_last_thread_run_meta", {}).as(
      upsertLastThreadRunMetaSql({
        condition: inArray(
          agentRuns.id,
          db.select({ runId: cancelled.runId }).from(cancelled),
        ),
        completedAt,
      }),
    );
    // These registrations are transient runtime attachments, not stored
    // credentials or history. Do not run disconnected account cleanup here.
    const removedDiagnostics = db.$with("clerk_removed_run_diagnostics").as(
      db
        .delete(agentRunConnectorDiagnosticRegistrations)
        .where(
          inArray(
            agentRunConnectorDiagnosticRegistrations.runId,
            db.select({ runId: cancelled.runId }).from(cancelled),
          ),
        )
        .returning({ runId: agentRunConnectorDiagnosticRegistrations.runId }),
    );
    const released = db.$with("clerk_released_run_slots").as(
      db
        .delete(activeAgentRuns)
        .where(
          inArray(
            activeAgentRuns.runId,
            db.select({ id: cancelled.runId }).from(cancelled),
          ),
        )
        .returning({
          runId: activeAgentRuns.runId,
          orgId: activeAgentRuns.orgId,
        }),
    );
    const runs = await db
      .with(
        cancelled,
        capturedBilling,
        lastThreadMeta,
        removedDiagnostics,
        released,
      )
      .select({
        completion: cancelled._.selectedFields,
        releasedOrgId: released.orgId,
      })
      .from(cancelled)
      .leftJoin(released, eq(released.runId, cancelled.runId));
    signal.throwIfAborted();
    return publishBulkCancellations(runs, completedAt);
  },
);

function bannedUserAccountCleanupCondition() {
  return sql`EXISTS (
        SELECT 1 FROM banned_runs
        WHERE banned_runs.model_provider_id = ${modelProviderAccounts.id}
          AND banned_runs.org_id = ${modelProviderAccounts.orgId}
          AND banned_runs.user_id = ${modelProviderAccounts.userId}
      )
      AND NOT EXISTS (
        SELECT 1 FROM ${agentRuns}
        WHERE ${eq(agentRuns.modelProviderId, modelProviderAccounts.id)}
          AND ${eq(agentRuns.orgId, modelProviderAccounts.orgId)}
          AND ${eq(agentRuns.userId, modelProviderAccounts.userId)}
          AND ${agentRuns.status} IN ('pending', 'running')
          AND NOT EXISTS (
            SELECT 1 FROM banned_runs WHERE banned_runs.id = ${agentRuns.id}
          )
      )`;
}

function bannedUserProviderCleanupCondition() {
  return sql`${modelProviders.id} IN (
      SELECT model_provider_id FROM banned_removed_accounts
    ) AND NOT EXISTS (
      SELECT 1 FROM ${modelProviderAccounts}
      WHERE ${eq(modelProviderAccounts.modelProviderId, modelProviders.id)}
        AND NOT EXISTS (
          SELECT 1 FROM banned_removed_accounts
          WHERE banned_removed_accounts.id = ${modelProviderAccounts.id}
        )
    )`;
}

function publishBulkCancellations(
  runs: readonly {
    readonly completion: RunCompletionMetadata & {
      readonly runnerGroup: string | null;
    };
    readonly releasedOrgId: string | null;
  }[],
  completedAt: Date,
) {
  recordRunCompletionSnapshots(
    runs.map(({ completion }) => {
      return { ...completion, status: "cancelled" };
    }),
    completedAt,
  );
  return runs.map(({ completion, releasedOrgId }) => {
    const { runId, orgId, userId, runnerGroup, startedAt } = completion;
    return { runId, orgId, userId, runnerGroup, startedAt, releasedOrgId };
  });
}

function bannedUserCancellableRunsCondition(userId: string) {
  return and(
    eq(agentRuns.userId, userId),
    inArray(agentRuns.status, ["pending", "running"]),
  );
}

const bannedRunRows = alias(agentRuns, "banned_runs");

function bannedSlotReleaseCondition() {
  const query = new QueryBuilder();
  return and(
    inArray(
      activeAgentRuns.runId,
      query
        .select({ runId: sql`${bannedRunRows.id}`.mapWith(agentRuns.id) })
        .from(sql`banned_runs`)
        .where(isNull(bannedRunRows.startedAt)),
    ),
    gte(query.select({ total: count() }).from(sql`banned_run_billing`), 0),
    gte(sql`(SELECT ${count()} FROM banned_last_thread_run_meta)`, 0),
    gte(
      query.select({ total: count() }).from(sql`banned_removed_diagnostics`),
      0,
    ),
    gte(
      query.select({ total: count() }).from(sql`banned_removed_providers`),
      0,
    ),
  );
}

function bannedAccountCleanupWhere() {
  const query = new QueryBuilder();
  return and(
    isNotNull(modelProviderAccounts.disconnectedAt),
    bannedUserAccountCleanupCondition(),
    gte(query.select({ total: count() }).from(sql`banned_run_billing`), 0),
    gte(sql`(SELECT ${count()} FROM banned_last_thread_run_meta)`, 0),
    gte(
      query.select({ total: count() }).from(sql`banned_removed_diagnostics`),
      0,
    ),
  );
}

// Ban behavior is deliberately separate from account-deletion stop behavior.
// The entry observes cancellation after scheduling committed releases and
// notifying runners, preserving this finite write's existing abort boundary.
export const cancelClerkBannedUserRuns$ = command(
  async function cancelClerkBannedUserRuns(
    { set },
    userId: string,
    _signal: AbortSignal,
  ) {
    const db = set(writeDb$);
    const completedAt = nowDate();
    const cancelled = db.$with("banned_runs").as(
      db
        .update(agentRuns)
        .set({
          status: "cancelled",
          completedAt,
          failureReason: null,
          runnerCancellationMode: "hard",
        })
        .where(bannedUserCancellableRunsCondition(userId))
        .returning({ ...cancelledRunFields }),
    );
    const cancelledIds = db.select({ runId: cancelled.runId }).from(cancelled);
    const capturedBilling = db
      .$with("banned_run_billing", { runId: billingRunAttribution.runId })
      .as(
        captureBillingRunTerminalSql({
          condition: inArray(agentRuns.id, cancelledIds),
          status: "cancelled",
          completedAt,
        }),
      );
    const lastThreadMeta = db.$with("banned_last_thread_run_meta", {}).as(
      upsertLastThreadRunMetaSql({
        condition: inArray(agentRuns.id, cancelledIds),
        completedAt,
      }),
    );
    const removedDiagnostics = db
      .$with("banned_removed_diagnostics")
      .as(
        db
          .delete(agentRunConnectorDiagnosticRegistrations)
          .where(
            inArray(
              agentRunConnectorDiagnosticRegistrations.runId,
              cancelledIds,
            ),
          )
          .returning({ runId: agentRunConnectorDiagnosticRegistrations.runId }),
      );
    const removedAccounts = db.$with("banned_removed_accounts").as(
      db
        .delete(modelProviderAccounts)
        .where(bannedAccountCleanupWhere())
        .returning({
          id: modelProviderAccounts.id,
          modelProviderId: modelProviderAccounts.modelProviderId,
        }),
    );
    const removedProviders = db
      .$with("banned_removed_providers")
      .as(
        db
          .delete(modelProviders)
          .where(bannedUserProviderCleanupCondition())
          .returning({ id: modelProviders.id }),
      );
    const retainedSlots = db.$with("banned_retained_slots").as(
      db
        .update(activeAgentRuns)
        .set(cancellationUpgradedSlotValues(cancelled))
        .from(cancelled)
        .where(
          and(
            eq(activeAgentRuns.runId, cancelled.runId),
            isNotNull(cancelled.startedAt),
          ),
        )
        .returning({ runId: activeAgentRuns.runId }),
    );
    // Subtract winning terminal/deleted rows in-statement so slot release consumes all cleanup.
    const released = db.$with("banned_released_slots").as(
      db.delete(activeAgentRuns).where(bannedSlotReleaseCondition()).returning({
        runId: activeAgentRuns.runId,
        orgId: activeAgentRuns.orgId,
      }),
    );
    const runs = await db
      .with(
        cancelled,
        capturedBilling,
        lastThreadMeta,
        removedDiagnostics,
        removedAccounts,
        removedProviders,
        retainedSlots,
        released,
      )
      .select({
        completion: cancelled._.selectedFields,
        releasedOrgId: released.orgId,
      })
      .from(cancelled)
      .leftJoin(released, eq(released.runId, cancelled.runId));
    return publishBulkCancellations(runs, completedAt);
  },
);

interface StaleRunTimeoutCandidate {
  readonly id: string;
  readonly status: string;
  readonly chatThreadId: string | null;
}

type LockedTimeoutRun = Pick<
  typeof agentRuns.$inferSelect,
  | "status"
  | "launchSnapshot"
  | "orgId"
  | "userId"
  | "sandboxId"
  | "runnerGroup"
  | "chatThreadId"
>;

export interface StaleRunTimeoutResult {
  readonly previousStatus: "pending" | "running";
  readonly orgId: string;
  readonly userId: string;
  readonly sandboxId: string | null;
  readonly runnerGroup: string | null;
  readonly chatThreadId: string | null;
  readonly releasedSlots: readonly ReleasedRunSlot[];
}

type TimeoutTransactionResult =
  | { readonly kind: "retry"; readonly chatThreadId: string | null }
  | { readonly kind: "skipped" }
  | { readonly kind: "committed"; readonly timeout: StaleRunTimeoutResult };

const timeoutLockedRows = alias(agentRuns, "timeout_locked_run");
const timeoutActiveRows = alias(activeAgentRuns, "timeout_locked_active");
const timeoutTerminalRows = alias(agentRuns, "timeout_terminal_runs");

function timeoutRunLockQuery(runId: string) {
  return new QueryBuilder()
    .select({
      id: agentRuns.id,
      status: agentRuns.status,
      launchSnapshot: agentRuns.launchSnapshot,
      orgId: agentRuns.orgId,
      userId: agentRuns.userId,
      sandboxId: agentRuns.sandboxId,
      runnerGroup: agentRuns.runnerGroup,
      chatThreadId: agentRuns.chatThreadId,
    })
    .from(agentRuns)
    .where(eq(agentRuns.id, runId))
    .for("update", { of: agentRuns })
    .limit(1);
}

function timeoutActiveLockQuery(
  runId: string,
  status: string,
  expectedChatThreadId: string | null,
) {
  const query = new QueryBuilder();
  return query
    .select({
      runId: activeAgentRuns.runId,
      lastHeartbeatAt: activeAgentRuns.lastHeartbeatAt,
    })
    .from(activeAgentRuns)
    .where(
      and(
        eq(activeAgentRuns.runId, runId),
        exists(
          query
            .select({ id: sql`${timeoutLockedRows.id}`.mapWith(agentRuns.id) })
            .from(sql`timeout_locked_run`)
            .where(
              and(
                eq(timeoutLockedRows.status, status),
                inArray(timeoutLockedRows.status, ["pending", "running"]),
                expectedChatThreadId === null
                  ? isNull(timeoutLockedRows.chatThreadId)
                  : eq(timeoutLockedRows.chatThreadId, expectedChatThreadId),
              ),
            ),
        ),
      ),
    )
    .for("update", { of: activeAgentRuns });
}

function timeoutTransitionCondition(cutoff: Date) {
  // Both original locks precede the decision. Test the heartbeat returned by
  // its lock, so a refresh that committed while we waited prevents all writes.
  return and(
    eq(agentRuns.id, timeoutLockedRows.id),
    exists(
      new QueryBuilder()
        .select({
          id: sql`${timeoutActiveRows.runId}`.mapWith(activeAgentRuns.runId),
        })
        .from(sql`timeout_locked_active`)
        .where(lt(timeoutActiveRows.lastHeartbeatAt, cutoff)),
    ),
  );
}

function timeoutAccountCleanupCondition() {
  const query = new QueryBuilder();
  return and(
    isNotNull(modelProviderAccounts.disconnectedAt),
    gte(query.select({ count: count() }).from(sql`timeout_run_billing`), 0),
    gte(
      query.select({ count: count() }).from(sql`timeout_removed_diagnostics`),
      0,
    ),
    sql`EXISTS (
      SELECT 1 FROM timeout_terminal_runs
      WHERE timeout_terminal_runs.model_provider_id = ${modelProviderAccounts.id}
        AND timeout_terminal_runs.org_id = ${modelProviderAccounts.orgId}
        AND timeout_terminal_runs.user_id = ${modelProviderAccounts.userId}
    ) AND NOT EXISTS (
      SELECT 1 FROM ${agentRuns}
      WHERE ${eq(agentRuns.modelProviderId, modelProviderAccounts.id)}
        AND ${eq(agentRuns.orgId, modelProviderAccounts.orgId)}
        AND ${eq(agentRuns.userId, modelProviderAccounts.userId)}
        AND ${agentRuns.status} IN ('pending', 'running')
        AND NOT EXISTS (
          SELECT 1 FROM timeout_terminal_runs
          WHERE timeout_terminal_runs.id = ${agentRuns.id}
        )
    )`,
  );
}

function timeoutProviderCleanupCondition() {
  return sql`${modelProviders.id} IN (
    SELECT model_provider_id FROM timeout_removed_accounts
  ) AND NOT EXISTS (
    SELECT 1 FROM ${modelProviderAccounts}
    WHERE ${eq(modelProviderAccounts.modelProviderId, modelProviders.id)}
      AND NOT EXISTS (
        SELECT 1 FROM timeout_removed_accounts
        WHERE timeout_removed_accounts.id = ${modelProviderAccounts.id}
      )
  )`;
}

function timeoutSlotReleaseCondition() {
  const query = new QueryBuilder();
  return and(
    inArray(
      activeAgentRuns.runId,
      query
        .select({ id: sql`${timeoutTerminalRows.id}`.mapWith(agentRuns.id) })
        .from(sql`timeout_terminal_runs`),
    ),
    gte(query.select({ count: count() }).from(sql`timeout_run_billing`), 0),
    gte(
      query.select({ count: count() }).from(sql`timeout_removed_diagnostics`),
      0,
    ),
    gte(
      query.select({ count: count() }).from(sql`timeout_removed_providers`),
      0,
    ),
  );
}

type TimeoutStatementRow = LockedTimeoutRun & {
  readonly id: string;
  readonly lastHeartbeatAt: Date | null;
  readonly completion: RunCompletionMetadata | null;
  readonly releasedOrgId: string | null;
};

function timeoutStatementResult(
  row: TimeoutStatementRow | undefined,
  run: StaleRunTimeoutCandidate,
  expectedChatThreadId: string | null,
  cutoff: Date,
): TimeoutTransactionResult {
  if (!row) {
    return { kind: "skipped" };
  }
  if (row.chatThreadId !== expectedChatThreadId) {
    return { kind: "retry", chatThreadId: row.chatThreadId };
  }
  if (
    row.status !== run.status ||
    (row.status !== "pending" && row.status !== "running") ||
    row.lastHeartbeatAt === null ||
    row.lastHeartbeatAt >= cutoff
  ) {
    return { kind: "skipped" };
  }
  if (row.completion === null) {
    throw new Error("Locked stale run lost its timeout transition");
  }
  return {
    kind: "committed",
    timeout: {
      previousStatus: row.status,
      orgId: row.orgId,
      userId: row.userId,
      sandboxId: row.sandboxId,
      runnerGroup: row.runnerGroup,
      chatThreadId: row.chatThreadId,
      releasedSlots:
        row.releasedOrgId === null
          ? []
          : [{ runId: row.id, orgId: row.releasedOrgId }],
    },
  };
}

const timeoutTerminalFields = {
  ...runCompletionFields,
  modelProviderId: agentRuns.modelProviderId,
} as const;

function timeoutTerminalValues(completedAt: Date) {
  return {
    status: "timeout" as const,
    runnerCancellationMode: "hard" as const,
    completedAt,
    failureReason: "unknown",
  };
}

export const commitStaleRunTimeout$ = command(
  async (
    { set },
    run: StaleRunTimeoutCandidate,
    cutoff: Date,
    signal: AbortSignal,
  ): Promise<StaleRunTimeoutResult | undefined> => {
    const db = set(writeDb$);
    let expectedChatThreadId = run.chatThreadId;
    while (true) {
      signal.throwIfAborted();
      const completedAt = nowDate();
      const locked = db
        .$with("timeout_locked_run")
        .as(timeoutRunLockQuery(run.id));
      const active = db
        .$with("timeout_locked_active")
        .as(timeoutActiveLockQuery(run.id, run.status, expectedChatThreadId));
      const terminal = db.$with("timeout_terminal_runs").as(
        db
          .update(agentRuns)
          .set(timeoutTerminalValues(completedAt))
          .from(locked)
          .where(timeoutTransitionCondition(cutoff))
          .returning({ ...timeoutTerminalFields }),
      );
      const billing = db
        .$with("timeout_run_billing", { runId: billingRunAttribution.runId })
        .as(
          captureBillingRunTerminalSql({
            condition: inArray(
              agentRuns.id,
              db.select({ id: terminal.runId }).from(terminal),
            ),
            status: "timeout",
            completedAt,
          }),
        );
      const diagnostics = db.$with("timeout_removed_diagnostics").as(
        db
          .delete(agentRunConnectorDiagnosticRegistrations)
          .where(
            inArray(
              agentRunConnectorDiagnosticRegistrations.runId,
              db.select({ id: terminal.runId }).from(terminal),
            ),
          )
          .returning({ runId: agentRunConnectorDiagnosticRegistrations.runId }),
      );
      const accounts = db.$with("timeout_removed_accounts").as(
        db
          .delete(modelProviderAccounts)
          .where(timeoutAccountCleanupCondition())
          .returning({
            id: modelProviderAccounts.id,
            modelProviderId: modelProviderAccounts.modelProviderId,
          }),
      );
      const providers = db
        .$with("timeout_removed_providers")
        .as(
          db
            .delete(modelProviders)
            .where(timeoutProviderCleanupCondition())
            .returning({ id: modelProviders.id }),
        );
      const released = db.$with("timeout_released_slots").as(
        db
          .delete(activeAgentRuns)
          .where(timeoutSlotReleaseCondition())
          .returning({
            runId: activeAgentRuns.runId,
            orgId: activeAgentRuns.orgId,
          }),
      );
      const [row] = await db
        .with(
          locked,
          active,
          terminal,
          billing,
          diagnostics,
          accounts,
          providers,
          released,
        )
        .select({
          id: locked.id,
          status: locked.status,
          launchSnapshot: locked.launchSnapshot,
          orgId: locked.orgId,
          userId: locked.userId,
          sandboxId: locked.sandboxId,
          runnerGroup: locked.runnerGroup,
          chatThreadId: locked.chatThreadId,
          lastHeartbeatAt: active.lastHeartbeatAt,
          completion: terminal._.selectedFields,
          releasedOrgId: released.orgId,
        })
        .from(locked)
        .leftJoin(active, eq(active.runId, locked.id))
        .leftJoin(terminal, eq(terminal.runId, locked.id))
        .leftJoin(released, eq(released.runId, locked.id));
      signal.throwIfAborted();
      recordCommittedRunTransition(row?.completion, "timeout", completedAt);
      const result = timeoutStatementResult(
        row,
        run,
        expectedChatThreadId,
        cutoff,
      );
      if (result.kind === "retry") {
        expectedChatThreadId = result.chatThreadId;
        continue;
      }
      return result.kind === "committed" ? result.timeout : undefined;
    }
  },
);
