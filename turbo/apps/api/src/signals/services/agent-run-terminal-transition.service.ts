import {
  unacceptedAccountCleanupCondition,
  unacceptedProviderCleanupCondition,
} from "./unstarted-run-cleanup";
import type { RunnerCancellationMode } from "@okouai/api-contracts/contracts/runners";
import { upsertLastThreadRunMetaSql } from "@okouai/db/operations/last-thread-run-meta";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import {
  normalizeRunFailureReason,
  type RunFailureReasonToken,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { agentRunConnectorDiagnosticRegistrations } from "@okouai/db/schema/agent-run-connector-diagnostic-registration";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { modelProviders } from "@okouai/db/schema/model-provider";
import { command } from "ccstate";
import { alias, PgDialect, QueryBuilder } from "drizzle-orm/pg-core";
import {
  and,
  count,
  eq,
  inArray,
  isNotNull,
  isNull,
  notInArray,
  or,
  sql,
  type Param,
  type SQL,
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
import type { TerminalRunCallbackSnapshot } from "./chat-run-state-read.service";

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
  readonly runSnapshot: TerminalRunCallbackSnapshot;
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

type LockedCancellationRun = ActiveTerminalRun &
  Pick<
    typeof activeAgentRuns.$inferSelect,
    "prompt" | "lastEventSequence" | "autonomyBudget"
  >;

/** Build only result values; this helper has no capabilities. */
function cancellationResult(
  run: LockedCancellationRun & { readonly status: string },
  apiStartTime: number,
  runnerCancellationMode: RunnerCancellationMode | null,
  runnerCancellationChanged: boolean,
  alreadyCancelled: boolean,
): CancelRunResult {
  // Launch always writes the prompt with the active row.
  if (run.prompt === null) {
    throw new Error(`Active Run ${run.runId} has no launch prompt`);
  }
  return {
    apiStartTime,
    runId: run.runId,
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
    runSnapshot: {
      chatThreadId: run.chatThreadId,
      triggerSource: run.triggerSource,
      orgId: run.orgId,
      userId: run.userId,
      prompt: run.prompt,
      status: "cancelled",
      failureReason: null,
      modelProvider: run.modelProvider,
      modelRuntimeProvider: run.modelRuntimeProvider,
      selectedModel: run.selectedModel,
      lastEventSequence: run.lastEventSequence,
      autonomyBudget: run.autonomyBudget,
      completedAt: new Date(apiStartTime),
    },
  };
}

const ACTIVE_STATUSES = ["pending", "running"] as const;
type ActiveStatus = (typeof ACTIVE_STATUSES)[number];

function isActiveStatus(status: string): status is ActiveStatus {
  return (ACTIVE_STATUSES as readonly string[]).includes(status);
}

function withLaunchStatus<
  TRun extends { readonly runId: string; readonly status: string | null },
>(run: TRun): TRun & { readonly status: string } {
  // Launch always writes the status with the active row.
  if (run.status === null) {
    throw new Error(`Active Run ${run.runId} has no status`);
  }
  return { ...run, status: run.status };
}

/**
 * Terminal statements decide from the locked `active_agent_runs` row. Its
 * fields feed results, completion telemetry and the agent_runs dual-write.
 */
const activeTerminalRunFields = {
  runId: activeAgentRuns.runId,
  orgId: activeAgentRuns.orgId,
  userId: activeAgentRuns.userId,
  chatThreadId: activeAgentRuns.chatThreadId,
  status: activeAgentRuns.status,
  sessionId: activeAgentRuns.frameworkSessionId,
  framework: sql`${activeAgentRuns.launchSnapshot}->>'framework'`
    .mapWith(nullableDriverValueDecoder(pgTextDecoder))
    .as("launch_framework"),
  triggerSource: activeAgentRuns.triggerSource,
  modelProvider: activeAgentRuns.modelProvider,
  modelProviderId: activeAgentRuns.modelProviderId,
  modelRuntimeProvider: activeAgentRuns.modelRuntimeProvider,
  modelRuntimeModel: activeAgentRuns.modelRuntimeModel,
  selectedModel: activeAgentRuns.selectedModel,
  sandboxId: activeAgentRuns.sandboxId,
  sandboxStartupPath: activeAgentRuns.sandboxStartupPath,
  runnerGroup: activeAgentRuns.runnerGroup,
  runnerHostname: activeAgentRuns.runnerHostname,
  runnerId: activeAgentRuns.runnerId,
  runnerHeartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
  runnerCancellationMode: activeAgentRuns.runnerCancellationMode,
  cancellationRecoveryCompleted: activeAgentRuns.cancellationRecoveryCompleted,
  startedAt: activeAgentRuns.startedAt,
} as const;

type RunCompletionMetadata = Omit<RunCompletionSnapshot, "status">;

type ActiveTerminalRun = Omit<RunCompletionMetadata, "failureReason"> &
  Pick<
    typeof activeAgentRuns.$inferSelect,
    | "status"
    | "modelProviderId"
    | "sandboxId"
    | "runnerGroup"
    | "runnerCancellationMode"
    | "cancellationRecoveryCompleted"
  >;

function runCompletionMetadata(
  run: ActiveTerminalRun,
  failureReason: string | null,
): RunCompletionMetadata {
  return {
    runId: run.runId,
    userId: run.userId,
    orgId: run.orgId,
    chatThreadId: run.chatThreadId,
    failureReason,
    sessionId: run.sessionId,
    framework: run.framework,
    triggerSource: run.triggerSource,
    modelProvider: run.modelProvider,
    modelRuntimeProvider: run.modelRuntimeProvider,
    modelRuntimeModel: run.modelRuntimeModel,
    selectedModel: run.selectedModel,
    runnerHostname: run.runnerHostname,
    runnerId: run.runnerId,
    runnerHeartbeatGeneration: run.runnerHeartbeatGeneration,
    sandboxStartupPath: run.sandboxStartupPath,
    startedAt: run.startedAt,
  };
}

function recordCommittedRunTransition(
  completion: RunCompletionMetadata | null | undefined,
  status: "failed" | "cancelled" | "timeout",
  completedAt: Date,
): void {
  if (completion) {
    recordRunCompletionSnapshot({ ...completion, status }, completedAt);
  }
}

function sqlConditions(conditions: readonly SQL[]): SQL {
  return sql.join([...conditions], sql` AND `);
}

/**
 * Lock-only: old instances still update agent_runs before active_agent_runs,
 * so take the agent_runs row locks first until agent_runs stops being written.
 */
function agentRunLocksSql(activeScope: SQL): SQL {
  return sql`SELECT ${agentRuns.id} FROM ${agentRuns}
    WHERE ${agentRuns.id} IN (
      SELECT ${activeAgentRuns.runId} FROM ${activeAgentRuns}
      WHERE ${activeScope}
    )
    ORDER BY ${agentRuns.id}
    FOR UPDATE`;
}

/** Scope the authoritative active row lock after the agent_runs lock CTE. */
function lockedActiveScope(activeScope: SQL, lockCte: string): SQL {
  return sqlConditions([activeScope, barrier(lockCte)]);
}

function runIdsFrom(cte: string, where?: SQL): SQL {
  return sql`(SELECT id FROM ${sql.identifier(cte)}${
    where ? sql` WHERE ${where}` : sql``
  })`;
}

function barrier(cte: string): SQL {
  return sql`(SELECT ${count()} FROM ${sql.identifier(cte)}) >= 0`;
}

/** Dual-write of a decided terminal transition into agent_runs. */
function agentRunHistorySql(
  set: Record<string, SQL | Param>,
  source: string,
  idColumn = "id",
): SQL {
  return new PgDialect().buildUpdateQuery({
    table: agentRuns,
    set,
    from: sql`${sql.identifier(source)}`,
    joins: [],
    where: sql`${agentRuns.id} = ${sql.identifier(source)}.${sql.identifier(idColumn)}`,
  });
}

function cancellationActiveScope(args: CancelRunArgs): SQL {
  return sqlConditions([
    sql`${activeAgentRuns.runId} = ${args.runId.toLowerCase()}`,
    sql`${activeAgentRuns.userId} = ${args.userId}`,
    sql`${activeAgentRuns.orgId} = ${args.orgId}`,
    ...(args.userRequested
      ? [sql`${activeAgentRuns.triggerSource} IS DISTINCT FROM 'proactive'`]
      : []),
  ]);
}

const lockedCancellationRunFields = {
  ...activeTerminalRunFields,
  prompt: activeAgentRuns.prompt,
  lastEventSequence: activeAgentRuns.lastEventSequence,
  autonomyBudget: activeAgentRuns.autonomyBudget,
} as const;

const cancellationLockedRows = alias(
  activeAgentRuns,
  "cancellation_locked_run",
);

function cancellationTerminalRunsSql(mode: RunnerCancellationMode): SQL {
  // A Run without recovery state cannot honor a soft request.
  return sql`SELECT run_id AS id, org_id, user_id, model_provider_id,
      started_at,
      CASE WHEN cancellation_recovery_completed IS NULL THEN 'hard'
        ELSE ${mode} END AS runner_cancellation_mode
    FROM cancellation_locked_run
    WHERE status IN ('pending', 'running')`;
}

function cancellationHardUpgradeCondition(
  args: Pick<
    CancelRunArgs,
    "preserveExistingCancellation" | "runnerCancellationMode"
  >,
) {
  return and(
    eq(activeAgentRuns.runId, cancellationLockedRows.runId),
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
  return and(
    isNotNull(modelProviderAccounts.disconnectedAt),
    barrier("cancellation_last_thread_run_meta"),
    barrier("cancellation_removed_diagnostics"),
    sql`EXISTS (
    SELECT 1 FROM cancellation_terminal_runs
    WHERE cancellation_terminal_runs.model_provider_id = ${modelProviderAccounts.id}
      AND cancellation_terminal_runs.org_id = ${modelProviderAccounts.orgId}
      AND cancellation_terminal_runs.user_id = ${modelProviderAccounts.userId}
  ) AND NOT EXISTS (
    SELECT 1 FROM ${activeAgentRuns}
    WHERE ${eq(activeAgentRuns.modelProviderId, modelProviderAccounts.id)}
      AND ${eq(activeAgentRuns.orgId, modelProviderAccounts.orgId)}
      AND ${eq(activeAgentRuns.userId, modelProviderAccounts.userId)}
      AND ${activeAgentRuns.status} IN ('pending', 'running')
      AND NOT EXISTS (
        SELECT 1 FROM cancellation_terminal_runs
        WHERE cancellation_terminal_runs.id = ${activeAgentRuns.runId}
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
  return sqlConditions([
    sql`${activeAgentRuns.runId} IN ${runIdsFrom(
      "cancellation_terminal_runs",
      sql`started_at IS NULL`,
    )}`,
    barrier("cancellation_last_thread_run_meta"),
    barrier("cancellation_removed_diagnostics"),
    barrier("cancellation_removed_providers"),
  ]);
}

type CommittedCancellationRow = LockedCancellationRun & {
  readonly status: string;
  readonly upgradedRunId: string | null;
  readonly releasedOrgId: string | null;
};

function committedCancellationResult(
  run: CommittedCancellationRow | undefined,
  args: CancelRunArgs,
  apiStartTime: number,
) {
  // A finished Run no longer has an active row and is reported as missing.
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

function cancellationTerminalHistorySql(completedAt: Date) {
  return agentRunHistorySql(
    {
      status: sql.param("cancelled", agentRuns.status),
      failureReason: sql`NULL`,
      completedAt: sql.param(completedAt, agentRuns.completedAt),
      runnerCancellationMode: sql`cancellation_terminal_runs.runner_cancellation_mode`,
    },
    "cancellation_terminal_runs",
  );
}

function cancellationHardUpgradeHistorySql() {
  return agentRunHistorySql(
    {
      runnerCancellationMode: sql.param(
        "hard",
        agentRuns.runnerCancellationMode,
      ),
    },
    "cancellation_hard_upgrade",
    "run_id",
  );
}

/** The tenant-scoped active row lock classifies current state, followed by
 * one atomic terminal/billing/cleanup/slot statement. Started slots remain
 * held. The entry's existing post-commit abort and scheduling order is retained. */
export const commitRunCancellation$ = command(
  async ({ set }, args: CancelRunArgs, signal: AbortSignal) => {
    const apiStartTime = args.apiStartTime ?? now();
    const writeDb = set(writeDb$);
    const completedAt = new Date(apiStartTime);
    const scope = cancellationActiveScope(args);
    const runLock = writeDb
      .$with("cancellation_run_lock", {})
      .as(agentRunLocksSql(scope));
    const locked = writeDb
      .$with("cancellation_locked_run")
      .as(
        new QueryBuilder()
          .select(lockedCancellationRunFields)
          .from(activeAgentRuns)
          .where(lockedActiveScope(scope, "cancellation_run_lock"))
          .for("update"),
      );
    const terminal = writeDb
      .$with("cancellation_terminal_runs", {})
      .as(cancellationTerminalRunsSql(args.runnerCancellationMode));
    const terminalHistory = writeDb
      .$with("cancellation_terminal_history", {})
      .as(cancellationTerminalHistorySql(completedAt));
    const hardUpgrade = writeDb
      .$with("cancellation_hard_upgrade")
      .as(
        writeDb
          .update(activeAgentRuns)
          .set({ runnerCancellationMode: "hard" })
          .from(locked)
          .where(cancellationHardUpgradeCondition(args))
          .returning({ runId: activeAgentRuns.runId }),
      );
    const hardUpgradeHistory = writeDb
      .$with("cancellation_hard_upgrade_history", {})
      .as(cancellationHardUpgradeHistorySql());
    const lastThreadMeta = writeDb
      .$with("cancellation_last_thread_run_meta", {})
      .as(
        upsertLastThreadRunMetaSql({
          condition: sql`${activeAgentRuns.runId} IN ${runIdsFrom("cancellation_terminal_runs")}`,
          completedAt,
        }),
      );
    const diagnostics = writeDb.$with("cancellation_removed_diagnostics").as(
      writeDb
        .delete(agentRunConnectorDiagnosticRegistrations)
        .where(
          sql`${agentRunConnectorDiagnosticRegistrations.runId} IN ${runIdsFrom("cancellation_terminal_runs")}`,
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
    const released = writeDb.$with("cancellation_released_slots").as(
      writeDb
        .delete(activeAgentRuns)
        .where(cancellationSlotReleaseCondition())
        .returning({
          runId: activeAgentRuns.runId,
          orgId: activeAgentRuns.orgId,
        }),
    );
    const [row] = await writeDb
      .with(
        runLock,
        locked,
        terminal,
        terminalHistory,
        hardUpgrade,
        hardUpgradeHistory,
        lastThreadMeta,
        diagnostics,
        accounts,
        providers,
        retainedSlots,
        released,
      )
      .select({
        ...locked._.selectedFields,
        upgradedRunId: hardUpgrade.runId,
        releasedOrgId: released.orgId,
      })
      .from(locked)
      .leftJoin(hardUpgrade, eq(hardUpgrade.runId, locked.runId))
      .leftJoin(released, eq(released.runId, locked.runId));
    signal.throwIfAborted();
    const run = row && withLaunchStatus(row);
    if (run && isActiveStatus(run.status)) {
      recordCommittedRunTransition(
        runCompletionMetadata(run, null),
        "cancelled",
        completedAt,
      );
    }
    const result = committedCancellationResult(run, args, apiStartTime);
    // Only committed slot releases schedule picks, before other side effects.
    const releasedSlots =
      run === undefined || run.releasedOrgId === null
        ? []
        : [{ runId: run.runId, orgId: run.releasedOrgId }];
    return { result, releasedSlots };
  },
);

interface UnacceptedRunFailure {
  readonly runId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly owner: UnacceptedRunOwner | null;
  readonly failureReason?: RunFailureReasonToken;
}

function unacceptedActiveScope(args: UnacceptedRunFailure): SQL {
  return sqlConditions([
    sql`${activeAgentRuns.runId} = ${args.runId}`,
    sql`${activeAgentRuns.userId} = ${args.userId}`,
    sql`${activeAgentRuns.orgId} = ${args.orgId}`,
    sql`(${activeAgentRuns.status} IN ('pending', 'running')
      OR (${activeAgentRuns.status} = 'cancelled'
        AND ${activeAgentRuns.cancellationRecoveryCompleted} = false))`,
    args.owner
      ? sql`${activeAgentRuns.runnerId} = ${args.owner.runnerId}
        AND ${activeAgentRuns.runnerHeartbeatGeneration} = ${args.owner.heartbeatGeneration}`
      : sql`${activeAgentRuns.runnerId} IS NULL
        AND ${activeAgentRuns.runnerHeartbeatGeneration} IS NULL`,
  ]);
}

function unacceptedRunHistorySql(
  args: UnacceptedRunFailure,
  completedAt: Date,
) {
  const cancelled = sql`unaccepted_terminal_runs.status = 'cancelled'`;
  return agentRunHistorySql(
    {
      status: sql`CASE WHEN ${cancelled} THEN 'cancelled' ELSE 'failed' END`,
      completedAt: sql`COALESCE(${agentRuns.completedAt}, ${sql.param(completedAt, agentRuns.completedAt)})`,
      failureReason: sql`CASE WHEN ${cancelled} THEN NULL ELSE ${normalizeRunFailureReason(args.failureReason)} END`,
      // A preselected but definitely unaccepted process has no finalizer.
      cancellationRecoveryCompleted: sql`true`,
    },
    "unaccepted_terminal_runs",
  );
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
    const scope = unacceptedActiveScope(args);
    const runLock = db
      .$with("unaccepted_run_lock", {})
      .as(agentRunLocksSql(scope));
    const locked = db
      .$with("unaccepted_locked_run")
      .as(
        new QueryBuilder()
          .select(activeTerminalRunFields)
          .from(activeAgentRuns)
          .where(lockedActiveScope(scope, "unaccepted_run_lock"))
          .for("update"),
      );
    const terminal = db.$with("unaccepted_terminal_runs", {}).as(
      sql`SELECT run_id AS id, org_id, user_id, model_provider_id, status
        FROM unaccepted_locked_run`,
    );
    const terminalHistory = db
      .$with("unaccepted_terminal_history", {})
      .as(unacceptedRunHistorySql(args, completedAt));
    const terminalRunIds = runIdsFrom("unaccepted_terminal_runs");
    const lastThreadMeta = db.$with("unaccepted_last_thread_run_meta", {}).as(
      upsertLastThreadRunMetaSql({
        condition: sql`${activeAgentRuns.runId} IN ${terminalRunIds}`,
        completedAt,
      }),
    );
    const diagnostics = db.$with("unaccepted_removed_diagnostics").as(
      db
        .delete(agentRunConnectorDiagnosticRegistrations)
        .where(
          sql`${agentRunConnectorDiagnosticRegistrations.runId} IN ${terminalRunIds}`,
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
          sqlConditions([
            sql`${activeAgentRuns.runId} IN ${terminalRunIds}`,
            barrier("unaccepted_last_thread_run_meta"),
            barrier("unaccepted_removed_diagnostics"),
            barrier("unaccepted_removed_providers"),
          ]),
        )
        .returning({
          runId: activeAgentRuns.runId,
          orgId: activeAgentRuns.orgId,
        }),
    );
    const [row] = await db
      .with(
        runLock,
        locked,
        terminal,
        terminalHistory,
        lastThreadMeta,
        diagnostics,
        accounts,
        providers,
        released,
      )
      .select({
        ...locked._.selectedFields,
        releasedOrgId: released.orgId,
      })
      .from(locked)
      .leftJoin(released, eq(released.runId, locked.runId));
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    // The cancelled branch repairs a previous terminal transition.
    const status = row.status === "cancelled" ? "cancelled" : "failed";
    const failureReason =
      status === "cancelled"
        ? null
        : normalizeRunFailureReason(args.failureReason);
    if (status === "failed") {
      recordCommittedRunTransition(
        runCompletionMetadata(row, failureReason),
        "failed",
        completedAt,
      );
    }
    const { runId, orgId, userId, releasedOrgId } = row;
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

/** Agent_runs dual-write shared by bulk cancellations. */
function bulkCancellationHistorySql(source: string, completedAt: Date) {
  return agentRunHistorySql(
    {
      status: sql.param("cancelled", agentRuns.status),
      completedAt: sql.param(completedAt, agentRuns.completedAt),
      failureReason: sql`NULL`,
      runnerCancellationMode: sql.param(
        "hard",
        agentRuns.runnerCancellationMode,
      ),
    },
    source,
  );
}

/** Clerk deletion stops runtime work without erasing credentials or history.
 * This owner-scoped statement commits terminal cancellation, transient diagnostic cleanup, and all held slots together, including started
 * runs. Only committed releases schedule picks; notification stays with Clerk.
 */
export const commitClerkDeletedOwnerRuns$ = command(
  async ({ set }, owner: DeletedOwner, signal: AbortSignal) => {
    const db = set(writeDb$);
    const scope = sqlConditions([
      owner.kind === "user"
        ? sql`${activeAgentRuns.userId} = ${owner.userId}`
        : sql`${activeAgentRuns.orgId} = ${owner.orgId}`,
      sql`${activeAgentRuns.status} IN ('pending', 'running')`,
    ]);
    const completedAt = nowDate();
    const runLocks = db
      .$with("clerk_run_locks", {})
      .as(agentRunLocksSql(scope));
    const cancelled = db
      .$with("clerk_stopped_runs")
      .as(
        new QueryBuilder()
          .select(activeTerminalRunFields)
          .from(activeAgentRuns)
          .where(lockedActiveScope(scope, "clerk_run_locks"))
          .for("update"),
      );
    const terminal = db
      .$with("clerk_terminal_runs", {})
      .as(sql`SELECT run_id AS id FROM clerk_stopped_runs`);
    const terminalHistory = db
      .$with("clerk_terminal_history", {})
      .as(bulkCancellationHistorySql("clerk_terminal_runs", completedAt));
    const terminalRunIds = runIdsFrom("clerk_terminal_runs");
    const lastThreadMeta = db.$with("clerk_last_thread_run_meta", {}).as(
      upsertLastThreadRunMetaSql({
        condition: sql`${activeAgentRuns.runId} IN ${terminalRunIds}`,
        completedAt,
      }),
    );
    // These registrations are transient runtime attachments, not stored
    // credentials or history. Do not run disconnected account cleanup here.
    const removedDiagnostics = db.$with("clerk_removed_run_diagnostics").as(
      db
        .delete(agentRunConnectorDiagnosticRegistrations)
        .where(
          sql`${agentRunConnectorDiagnosticRegistrations.runId} IN ${terminalRunIds}`,
        )
        .returning({ runId: agentRunConnectorDiagnosticRegistrations.runId }),
    );
    const released = db.$with("clerk_released_run_slots").as(
      db
        .delete(activeAgentRuns)
        .where(sql`${activeAgentRuns.runId} IN ${terminalRunIds}`)
        .returning({
          runId: activeAgentRuns.runId,
          orgId: activeAgentRuns.orgId,
        }),
    );
    const runs = await db
      .with(
        runLocks,
        cancelled,
        terminal,
        terminalHistory,
        lastThreadMeta,
        removedDiagnostics,
        released,
      )
      .select({
        ...cancelled._.selectedFields,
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
        SELECT 1 FROM banned_terminal_runs
        WHERE banned_terminal_runs.model_provider_id = ${modelProviderAccounts.id}
          AND banned_terminal_runs.org_id = ${modelProviderAccounts.orgId}
          AND banned_terminal_runs.user_id = ${modelProviderAccounts.userId}
      )
      AND NOT EXISTS (
        SELECT 1 FROM ${activeAgentRuns}
        WHERE ${eq(activeAgentRuns.modelProviderId, modelProviderAccounts.id)}
          AND ${eq(activeAgentRuns.orgId, modelProviderAccounts.orgId)}
          AND ${eq(activeAgentRuns.userId, modelProviderAccounts.userId)}
          AND ${activeAgentRuns.status} IN ('pending', 'running')
          AND NOT EXISTS (
            SELECT 1 FROM banned_terminal_runs
            WHERE banned_terminal_runs.id = ${activeAgentRuns.runId}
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
  runs: readonly (ActiveTerminalRun & {
    readonly releasedOrgId: string | null;
  })[],
  completedAt: Date,
) {
  recordRunCompletionSnapshots(
    runs.map((run) => {
      return { ...runCompletionMetadata(run, null), status: "cancelled" };
    }),
    completedAt,
  );
  return runs.map(
    ({ runId, orgId, userId, runnerGroup, startedAt, releasedOrgId }) => {
      return { runId, orgId, userId, runnerGroup, startedAt, releasedOrgId };
    },
  );
}

function bannedSlotReleaseCondition() {
  return sqlConditions([
    sql`${activeAgentRuns.runId} IN ${runIdsFrom(
      "banned_terminal_runs",
      sql`started_at IS NULL`,
    )}`,
    barrier("banned_last_thread_run_meta"),
    barrier("banned_removed_diagnostics"),
    barrier("banned_removed_providers"),
  ]);
}

function bannedAccountCleanupWhere() {
  return and(
    isNotNull(modelProviderAccounts.disconnectedAt),
    bannedUserAccountCleanupCondition(),
    barrier("banned_last_thread_run_meta"),
    barrier("banned_removed_diagnostics"),
  );
}

function bannedRetainedSlotsSql() {
  return new PgDialect().buildUpdateQuery({
    table: activeAgentRuns,
    set: {
      status: sql.param("cancelled", activeAgentRuns.status),
      runnerCancellationMode: sql.param(
        "hard",
        activeAgentRuns.runnerCancellationMode,
      ),
    },
    from: sql`banned_terminal_runs`,
    joins: [],
    where: and(
      eq(activeAgentRuns.runId, sql`banned_terminal_runs.id`),
      sql`banned_terminal_runs.started_at IS NOT NULL`,
    ),
    returning: [{ path: ["runId"], field: activeAgentRuns.runId }],
  });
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
    const scope = sqlConditions([
      sql`${activeAgentRuns.userId} = ${userId}`,
      sql`${activeAgentRuns.status} IN ('pending', 'running')`,
    ]);
    const runLocks = db
      .$with("banned_run_locks", {})
      .as(agentRunLocksSql(scope));
    const cancelled = db
      .$with("banned_runs")
      .as(
        new QueryBuilder()
          .select(activeTerminalRunFields)
          .from(activeAgentRuns)
          .where(lockedActiveScope(scope, "banned_run_locks"))
          .for("update"),
      );
    const terminal = db.$with("banned_terminal_runs", {}).as(
      sql`SELECT run_id AS id, org_id, user_id, model_provider_id, started_at
        FROM banned_runs`,
    );
    const terminalHistory = db
      .$with("banned_terminal_history", {})
      .as(bulkCancellationHistorySql("banned_terminal_runs", completedAt));
    const terminalRunIds = runIdsFrom("banned_terminal_runs");
    const lastThreadMeta = db.$with("banned_last_thread_run_meta", {}).as(
      upsertLastThreadRunMetaSql({
        condition: sql`${activeAgentRuns.runId} IN ${terminalRunIds}`,
        completedAt,
      }),
    );
    const removedDiagnostics = db.$with("banned_removed_diagnostics").as(
      db
        .delete(agentRunConnectorDiagnosticRegistrations)
        .where(
          sql`${agentRunConnectorDiagnosticRegistrations.runId} IN ${terminalRunIds}`,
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
    const retainedSlots = db
      .$with("banned_retained_slots", {})
      .as(bannedRetainedSlotsSql());
    // Subtract winning terminal/deleted rows in-statement so slot release consumes all cleanup.
    const released = db.$with("banned_released_slots").as(
      db.delete(activeAgentRuns).where(bannedSlotReleaseCondition()).returning({
        runId: activeAgentRuns.runId,
        orgId: activeAgentRuns.orgId,
      }),
    );
    const runs = await db
      .with(
        runLocks,
        cancelled,
        terminal,
        terminalHistory,
        lastThreadMeta,
        removedDiagnostics,
        removedAccounts,
        removedProviders,
        retainedSlots,
        released,
      )
      .select({
        ...cancelled._.selectedFields,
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

const lockedTimeoutRunFields = {
  ...activeTerminalRunFields,
  lastHeartbeatAt: activeAgentRuns.lastHeartbeatAt,
} as const;

/** The candidate is re-decided from the locked active row: unchanged status
 * and thread, and a heartbeat that is still stale after waiting for the lock. */
function timeoutTerminalRunsSql(
  run: StaleRunTimeoutCandidate,
  expectedChatThreadId: string | null,
  cutoff: Date,
): SQL {
  return sql`SELECT run_id AS id, org_id, user_id, model_provider_id
    FROM timeout_locked_run
    WHERE status = ${run.status}
      AND status IN ('pending', 'running')
      AND chat_thread_id IS NOT DISTINCT FROM ${expectedChatThreadId}::uuid
      AND last_heartbeat_at < ${sql.param(cutoff, activeAgentRuns.lastHeartbeatAt)}`;
}

function timeoutAccountCleanupCondition() {
  return and(
    isNotNull(modelProviderAccounts.disconnectedAt),
    barrier("timeout_removed_diagnostics"),
    sql`EXISTS (
      SELECT 1 FROM timeout_terminal_runs
      WHERE timeout_terminal_runs.model_provider_id = ${modelProviderAccounts.id}
        AND timeout_terminal_runs.org_id = ${modelProviderAccounts.orgId}
        AND timeout_terminal_runs.user_id = ${modelProviderAccounts.userId}
    ) AND NOT EXISTS (
      SELECT 1 FROM ${activeAgentRuns}
      WHERE ${eq(activeAgentRuns.modelProviderId, modelProviderAccounts.id)}
        AND ${eq(activeAgentRuns.orgId, modelProviderAccounts.orgId)}
        AND ${eq(activeAgentRuns.userId, modelProviderAccounts.userId)}
        AND ${activeAgentRuns.status} IN ('pending', 'running')
        AND NOT EXISTS (
          SELECT 1 FROM timeout_terminal_runs
          WHERE timeout_terminal_runs.id = ${activeAgentRuns.runId}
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
  return sqlConditions([
    sql`${activeAgentRuns.runId} IN ${runIdsFrom("timeout_terminal_runs")}`,
    barrier("timeout_removed_diagnostics"),
    barrier("timeout_removed_providers"),
  ]);
}

type TimeoutStatementRow = ActiveTerminalRun & {
  readonly lastHeartbeatAt: Date;
  readonly terminalRunId: string | null;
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
    row.lastHeartbeatAt >= cutoff
  ) {
    return { kind: "skipped" };
  }
  if (row.terminalRunId === null) {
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
          : [{ runId: row.runId, orgId: row.releasedOrgId }],
    },
  };
}

const TIMEOUT_FAILURE_REASON = "unknown";

export const commitStaleRunTimeout$ = command(
  async (
    { set },
    run: StaleRunTimeoutCandidate,
    cutoff: Date,
    signal: AbortSignal,
  ): Promise<StaleRunTimeoutResult | undefined> => {
    const db = set(writeDb$);
    let expectedChatThreadId = run.chatThreadId;
    const scope = sql`${activeAgentRuns.runId} = ${run.id}`;
    while (true) {
      signal.throwIfAborted();
      const completedAt = nowDate();
      const runLock = db
        .$with("timeout_run_lock", {})
        .as(agentRunLocksSql(scope));
      const locked = db
        .$with("timeout_locked_run")
        .as(
          new QueryBuilder()
            .select(lockedTimeoutRunFields)
            .from(activeAgentRuns)
            .where(lockedActiveScope(scope, "timeout_run_lock"))
            .for("update"),
        );
      const terminal = db
        .$with("timeout_terminal_runs", {
          id: sql`id`.mapWith(activeAgentRuns.runId).as("id"),
        })
        .as(timeoutTerminalRunsSql(run, expectedChatThreadId, cutoff));
      const terminalHistory = db.$with("timeout_terminal_history", {}).as(
        agentRunHistorySql(
          {
            status: sql.param("timeout", agentRuns.status),
            runnerCancellationMode: sql.param(
              "hard",
              agentRuns.runnerCancellationMode,
            ),
            completedAt: sql.param(completedAt, agentRuns.completedAt),
            failureReason: sql.param(
              TIMEOUT_FAILURE_REASON,
              agentRuns.failureReason,
            ),
          },
          "timeout_terminal_runs",
        ),
      );
      const diagnostics = db.$with("timeout_removed_diagnostics").as(
        db
          .delete(agentRunConnectorDiagnosticRegistrations)
          .where(
            sql`${agentRunConnectorDiagnosticRegistrations.runId} IN ${runIdsFrom("timeout_terminal_runs")}`,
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
          runLock,
          locked,
          terminal,
          terminalHistory,
          diagnostics,
          accounts,
          providers,
          released,
        )
        .select({
          ...locked._.selectedFields,
          terminalRunId: terminal.id,
          releasedOrgId: released.orgId,
        })
        .from(locked)
        .leftJoin(terminal, eq(terminal.id, locked.runId))
        .leftJoin(released, eq(released.runId, locked.runId));
      signal.throwIfAborted();
      if (row?.terminalRunId) {
        recordCommittedRunTransition(
          runCompletionMetadata(row, TIMEOUT_FAILURE_REASON),
          "timeout",
          completedAt,
        );
      }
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
