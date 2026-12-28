import { randomUUID } from "node:crypto";
import type { RunnerControlRun } from "../external/runner-control";
import type { RunnerCancellationMode } from "@okouai/api-contracts/contracts/runners";
import { upsertLastThreadRunMetaSql } from "@okouai/db/operations/last-thread-run-meta";
import {
  normalizeRunFailureReason,
  type RunFailureReasonToken,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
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
  type SQL,
  type WithSubquery,
} from "drizzle-orm";
import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
  pgInt8ToSafeIntegerDecoder,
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
import {
  canonicalChatEventInputQueries,
  canonicalChatEventInsertSql,
} from "./chat-event-append.service";
import { terminalChatEventPlan } from "./run-terminal-chat";
import { RUN_CANCELLED_MESSAGE } from "./run-error-format.service";

export interface CancelRunResult extends RunnerControlRun {
  readonly apiStartTime: number;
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
  Pick<typeof activeAgentRuns.$inferSelect, "autonomyBudget">;

/** Keep the locked process identity even when the same statement releases the slot. */
function committedOwner(run: ActiveTerminalRun) {
  return {
    runId: run.runId,
    runnerGroup: run.runnerGroup,
    hostname: run.runnerHostname,
    runnerId: run.runnerId,
    heartbeatGeneration: run.runnerHeartbeatGeneration,
  };
}

/** Build only result values; this helper has no capabilities. */
function cancellationResult(
  run: CommittedCancellationRow,
  apiStartTime: number,
  runnerCancellationMode: RunnerCancellationMode | null,
  runnerCancellationChanged: boolean,
  alreadyCancelled: boolean,
): CancelRunResult {
  return {
    apiStartTime,
    ...committedOwner(run),
    previousStatus: run.status,
    userId: run.userId,
    orgId: run.orgId,
    sandboxId: run.sandboxId,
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
      status: "cancelled",
      failureReason: null,
      modelProvider: run.modelProvider,
      modelRuntimeProvider: run.modelRuntimeProvider,
      selectedModel: run.selectedModel,
      lastEventSequence: null,
      autonomyBudget: run.autonomyBudget,
      completedAt: new Date(apiStartTime),
      terminalEvent: run.terminalEvent,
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
 * fields feed results and completion telemetry.
 */
const activeTerminalRunFields = {
  runId: activeAgentRuns.runId,
  orgId: activeAgentRuns.orgId,
  userId: activeAgentRuns.userId,
  chatThreadId: activeAgentRuns.chatThreadId,
  status: activeAgentRuns.status,
  debugRun:
    sql`(${activeAgentRuns.launchSnapshot}->'debugRun' = 'true'::jsonb) IS TRUE`
      .mapWith(pgBooleanDecoder)
      .as("debug_run"),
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
    debugRun: run.debugRun,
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

function runIdsFrom(cte: string, where?: SQL): SQL {
  return sql`(SELECT id FROM ${sql.identifier(cte)}${
    where ? sql` WHERE ${where}` : sql``
  })`;
}

function barrier(cte: string): SQL {
  return sql`(SELECT ${count()} FROM ${sql.identifier(cte)}) >= 0`;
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
  autonomyBudget: activeAgentRuns.autonomyBudget,
} as const;

const cancellationLockedRows = alias(
  activeAgentRuns,
  "cancellation_locked_run",
);

function cancellationTerminalRunsSql(mode: RunnerCancellationMode): SQL {
  // A Run without recovery state cannot honor a soft request.
  return sql`SELECT run_id AS id, org_id, user_id, model_provider_id,
      started_at, chat_thread_id, trigger_source,
      CASE WHEN cancellation_recovery_completed IS NULL THEN 'hard'
        ELSE ${mode} END AS runner_cancellation_mode
    FROM cancellation_locked_run
    WHERE status IN ('pending', 'running')`;
}

function terminalAccountCleanupCondition(
  terminalCte: string,
  barriers: readonly string[],
) {
  const terminal = sql.identifier(terminalCte);
  return and(
    isNotNull(modelProviderAccounts.disconnectedAt),
    ...barriers.map(barrier),
    sql`EXISTS (
      SELECT 1 FROM ${terminal}
      WHERE ${terminal}.model_provider_id = ${modelProviderAccounts.id}
        AND ${terminal}.org_id = ${modelProviderAccounts.orgId}
        AND ${terminal}.user_id = ${modelProviderAccounts.userId}
    ) AND NOT EXISTS (
      SELECT 1 FROM ${activeAgentRuns}
      WHERE ${eq(activeAgentRuns.modelProviderId, modelProviderAccounts.id)}
        AND ${eq(activeAgentRuns.orgId, modelProviderAccounts.orgId)}
        AND ${eq(activeAgentRuns.userId, modelProviderAccounts.userId)}
        AND ${activeAgentRuns.status} IN ('pending', 'running')
        AND NOT EXISTS (
          SELECT 1 FROM ${terminal}
          WHERE ${terminal}.id = ${activeAgentRuns.runId}
        )
    )`,
  );
}

function terminalProviderCleanupCondition(removedAccountsCte: string): SQL {
  const removedAccounts = sql.identifier(removedAccountsCte);
  return sql`${modelProviders.id} IN (
    SELECT model_provider_id FROM ${removedAccounts}
  ) AND NOT EXISTS (
    SELECT 1 FROM ${modelProviderAccounts}
    WHERE ${eq(modelProviderAccounts.modelProviderId, modelProviders.id)}
      AND NOT EXISTS (
        SELECT 1 FROM ${removedAccounts}
        WHERE ${removedAccounts}.id = ${modelProviderAccounts.id}
      )
  )`;
}

function retainedSlotsSql(terminalCte: string, mode: "hard" | "column"): SQL {
  const terminal = sql.identifier(terminalCte);
  return new PgDialect().buildUpdateQuery({
    table: activeAgentRuns,
    set: {
      status: sql.param("cancelled", activeAgentRuns.status),
      runnerCancellationMode:
        mode === "hard"
          ? sql.param("hard", activeAgentRuns.runnerCancellationMode)
          : sql`${terminal}.runner_cancellation_mode`,
    },
    from: sql`${terminal}`,
    joins: [],
    where: and(
      eq(activeAgentRuns.runId, sql`${terminal}.id`),
      sql`${terminal}.started_at IS NOT NULL`,
    ),
    returning: [{ path: ["runId"], field: activeAgentRuns.runId }],
  });
}

const buildTerminalCleanupCtes$ = command(
  (
    { set },
    options: {
      readonly prefix: string;
      readonly completedAt?: Date;
      readonly cleanupAccounts: boolean;
      readonly retainStartedMode?: "hard" | "column";
    },
  ) => {
    const db = set(writeDb$);
    const { prefix, completedAt, cleanupAccounts, retainStartedMode } = options;
    const terminalCte = `${prefix}_terminal_runs`;
    const terminalRunIds = runIdsFrom(terminalCte);
    const ctes: WithSubquery[] = [];
    const releaseBarriers: string[] = [];
    if (completedAt) {
      const metaName = `${prefix}_last_thread_run_meta`;
      ctes.push(
        db.$with(metaName, {}).as(
          upsertLastThreadRunMetaSql({
            condition: sql`${activeAgentRuns.runId} IN ${terminalRunIds}`,
            completedAt,
          }),
        ),
      );
      releaseBarriers.push(metaName);
    }
    const diagName = `${prefix}_removed_diagnostics`;
    ctes.push(
      db.$with(diagName).as(
        db
          .delete(agentRunConnectorDiagnosticRegistrations)
          .where(
            sql`${agentRunConnectorDiagnosticRegistrations.runId} IN ${terminalRunIds}`,
          )
          .returning({
            runId: agentRunConnectorDiagnosticRegistrations.runId,
          }),
      ),
    );
    releaseBarriers.push(diagName);
    if (cleanupAccounts) {
      const accountsName = `${prefix}_removed_accounts`;
      const providersName = `${prefix}_removed_providers`;
      ctes.push(
        db.$with(accountsName).as(
          db
            .delete(modelProviderAccounts)
            .where(
              terminalAccountCleanupCondition(terminalCte, releaseBarriers),
            )
            .returning({
              id: modelProviderAccounts.id,
              modelProviderId: modelProviderAccounts.modelProviderId,
            }),
        ),
        db
          .$with(providersName)
          .as(
            db
              .delete(modelProviders)
              .where(terminalProviderCleanupCondition(accountsName))
              .returning({ id: modelProviders.id }),
          ),
      );
      releaseBarriers.push(providersName);
    }
    if (retainStartedMode) {
      ctes.push(
        db
          .$with(`${prefix}_retained_slots`, {})
          .as(retainedSlotsSql(terminalCte, retainStartedMode)),
      );
    }
    const releaseIds = retainStartedMode
      ? runIdsFrom(terminalCte, sql`started_at IS NULL`)
      : terminalRunIds;
    const released = db.$with(`${prefix}_released_slots`).as(
      db
        .delete(activeAgentRuns)
        .where(
          sqlConditions([
            sql`${activeAgentRuns.runId} IN ${releaseIds}`,
            ...releaseBarriers.map(barrier),
          ]),
        )
        .returning({
          runId: activeAgentRuns.runId,
          orgId: activeAgentRuns.orgId,
        }),
    );
    ctes.push(released);
    return { ctes, released };
  },
);

type CommittedCancellationRow = LockedCancellationRun & {
  readonly status: string;
  readonly terminalEvent: TerminalRunCallbackSnapshot["terminalEvent"];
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

/** The tenant-scoped active row lock classifies current state, followed by
 * one atomic terminal/billing/cleanup/slot statement. Started slots remain
 * held. The entry's existing post-commit abort and scheduling order is retained. */
export const commitRunCancellation$ = command(
  async ({ set }, args: CancelRunArgs, signal: AbortSignal) => {
    const apiStartTime = args.apiStartTime ?? now();
    const writeDb = set(writeDb$);
    const completedAt = new Date(apiStartTime);
    const locked = writeDb
      .$with("cancellation_locked_run")
      .as(
        new QueryBuilder()
          .select(lockedCancellationRunFields)
          .from(activeAgentRuns)
          .where(cancellationActiveScope(args))
          .for("update"),
      );
    const terminal = writeDb
      .$with("cancellation_terminal_runs", {})
      .as(cancellationTerminalRunsSql(args.runnerCancellationMode));
    // A Runner can release its slot as soon as it sees cancellation. Commit
    // the marker here so every subsequent pick sees the interrupted turn.
    const marker = { id: randomUUID(), createdAt: nowDate() };
    const event = canonicalChatEventInputQueries({
      event: {
        ...marker,
        runId: args.runId,
        userId: args.userId,
        orgId: args.orgId,
        eventType: "run.cancelled",
        payload: { content: RUN_CANCELLED_MESSAGE },
      },
      thread: sql`SELECT t.id FROM cancellation_terminal_runs AS r
        JOIN ${chatThreads} AS t ON t.id = r.chat_thread_id
          AND t.user_id = r.user_id AND t.org_id = r.org_id
        WHERE r.trigger_source IS NOT NULL`,
    });
    const hardUpgrade = writeDb.$with("cancellation_hard_upgrade").as(
      writeDb
        .update(activeAgentRuns)
        .set({ runnerCancellationMode: "hard" })
        .from(locked)
        .where(
          and(
            eq(activeAgentRuns.runId, cancellationLockedRows.runId),
            eq(cancellationLockedRows.status, "cancelled"),
            !args.preserveExistingCancellation &&
              args.runnerCancellationMode === "hard"
              ? or(
                  isNull(cancellationLockedRows.runnerCancellationMode),
                  notInArray(cancellationLockedRows.runnerCancellationMode, [
                    "hard",
                  ]),
                )
              : sql`false`,
          ),
        )
        .returning({ runId: activeAgentRuns.runId }),
    );
    const { ctes, released } = set(buildTerminalCleanupCtes$, {
      prefix: "cancellation",
      completedAt,
      cleanupAccounts: true,
      retainStartedMode: "column",
    });
    const [row] = await writeDb
      .with(
        locked,
        terminal,
        writeDb.$with("input", {}).as(event.input),
        writeDb.$with("counts", {}).as(event.counts),
        writeDb.$with("reserved", {}).as(event.reserved),
        writeDb
          .$with("cancellation_event", {})
          .as(canonicalChatEventInsertSql("run-lifecycle")),
        hardUpgrade,
        ...ctes,
      )
      .select({
        ...locked._.selectedFields,
        cancellationSeqId: sql`(SELECT seq_id FROM cancellation_event)`.mapWith(
          nullableDriverValueDecoder(pgInt8ToSafeIntegerDecoder),
        ),
        upgradedRunId: hardUpgrade.runId,
        releasedOrgId: released.orgId,
      })
      .from(locked)
      .leftJoin(hardUpgrade, eq(hardUpgrade.runId, locked.runId))
      .leftJoin(released, eq(released.runId, locked.runId));
    signal.throwIfAborted();
    const run =
      row &&
      withLaunchStatus({
        ...row,
        terminalEvent:
          row.cancellationSeqId === null
            ? undefined
            : { ...marker, seqId: row.cancellationSeqId },
      });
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
    const locked = db
      .$with("unaccepted_locked_run")
      .as(
        new QueryBuilder()
          .select(activeTerminalRunFields)
          .from(activeAgentRuns)
          .where(unacceptedActiveScope(args))
          .for("update"),
      );
    const terminal = db.$with("unaccepted_terminal_runs", {}).as(
      sql`SELECT run_id AS id, org_id, user_id, model_provider_id, status
        FROM unaccepted_locked_run`,
    );
    const { ctes, released } = set(buildTerminalCleanupCtes$, {
      prefix: "unaccepted",
      completedAt,
      cleanupAccounts: true,
    });
    const [row] = await db
      .with(locked, terminal, ...ctes)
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
    const cancelled = db.$with("clerk_stopped_runs").as(
      new QueryBuilder()
        .select(activeTerminalRunFields)
        .from(activeAgentRuns)
        .where(scope)
        // Multi-Run transitions lock in Run ID order.
        .orderBy(activeAgentRuns.runId)
        .for("update"),
    );
    const terminal = db
      .$with("clerk_terminal_runs", {})
      .as(sql`SELECT run_id AS id FROM clerk_stopped_runs`);
    // Transient diagnostic registrations only; do not run disconnected account cleanup.
    const { ctes, released } = set(buildTerminalCleanupCtes$, {
      prefix: "clerk",
      completedAt,
      cleanupAccounts: false,
    });
    const runs = await db
      .with(cancelled, terminal, ...ctes)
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
  return runs.map((run) => {
    return { ...committedOwner(run), releasedOrgId: run.releasedOrgId };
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
    const cancelled = db.$with("banned_runs").as(
      new QueryBuilder()
        .select(activeTerminalRunFields)
        .from(activeAgentRuns)
        .where(scope)
        // Multi-Run transitions lock in Run ID order.
        .orderBy(activeAgentRuns.runId)
        .for("update"),
    );
    const terminal = db.$with("banned_terminal_runs", {}).as(
      sql`SELECT run_id AS id, org_id, user_id, model_provider_id, started_at
        FROM banned_runs`,
    );
    const { ctes, released } = set(buildTerminalCleanupCtes$, {
      prefix: "banned",
      completedAt,
      cleanupAccounts: true,
      retainStartedMode: "hard",
    });
    const runs = await db
      .with(cancelled, terminal, ...ctes)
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

export interface StaleRunTimeoutResult extends RunnerControlRun {
  readonly terminalEvent: TerminalRunCallbackSnapshot["terminalEvent"];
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
  return sql`SELECT run_id AS id, org_id, user_id, model_provider_id, chat_thread_id, trigger_source
    FROM timeout_locked_run
    WHERE status = ${run.status}
      AND status IN ('pending', 'running')
      AND chat_thread_id IS NOT DISTINCT FROM ${expectedChatThreadId}::uuid
      AND last_heartbeat_at < ${sql.param(cutoff, activeAgentRuns.lastHeartbeatAt)}`;
}

type TimeoutStatementRow = ActiveTerminalRun & {
  readonly lastHeartbeatAt: Date;
  readonly terminalRunId: string | null;
  readonly terminalEvent: TerminalRunCallbackSnapshot["terminalEvent"];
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
      terminalEvent: row.terminalEvent,
      orgId: row.orgId,
      userId: row.userId,
      sandboxId: row.sandboxId,
      ...committedOwner(row),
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
      const locked = db
        .$with("timeout_locked_run")
        .as(
          new QueryBuilder()
            .select(lockedTimeoutRunFields)
            .from(activeAgentRuns)
            .where(scope)
            .for("update"),
        );
      const terminal = db
        .$with("timeout_terminal_runs", {
          id: sql`id`.mapWith(activeAgentRuns.runId).as("id"),
        })
        .as(timeoutTerminalRunsSql(run, expectedChatThreadId, cutoff));
      const { ctes, released } = set(buildTerminalCleanupCtes$, {
        prefix: "timeout",
        cleanupAccounts: true,
      });
      const marker = terminalChatEventPlan({
        runId: run.id,
        chatThreadId: expectedChatThreadId,
        at: completedAt,
        terminalRuns: sql`timeout_terminal_runs`,
        contextType: null,
        failure: { reason: TIMEOUT_FAILURE_REASON, message: "Run timed out" },
      });
      const [row] = await db
        .with(locked, terminal, ...marker.ctes, ...ctes)
        .select({
          ...locked._.selectedFields,
          terminalRunId: terminal.id,
          terminalSeqId: marker.seqId,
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
        row && {
          ...row,
          terminalEvent:
            marker.marker && row.terminalSeqId !== null
              ? { ...marker.marker, seqId: row.terminalSeqId }
              : null,
        },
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
