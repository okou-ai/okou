import { nativeContinuationSchema } from "@okouai/api-contracts/contracts/runners";
import { normalizeRunFailureReason } from "@okouai/api-contracts/contracts/run-failure-reasons";
import {
  runResultSchema,
  runStatusSchema,
} from "@okouai/api-contracts/contracts/runs";
import { webhookCompleteContract } from "@okouai/api-contracts/contracts/webhooks";
import { upsertLastThreadRunMetaSql } from "@okouai/db/operations/last-thread-run-meta";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { agentRunConnectorDiagnosticRegistrations } from "@okouai/db/schema/agent-run-connector-diagnostic-registration";
import { and, count, countDistinct, eq, sql, type SQL } from "drizzle-orm";
import { PgDialect, QueryBuilder, type PgColumn } from "drizzle-orm/pg-core";
import {
  enum as zEnum,
  literal,
  string,
  uuid,
  type infer as zInfer,
} from "zod";
import {
  pgTextDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import {
  copyWorkflowTaskFact,
  workflowRewardCompletedEventInsert,
} from "./workflow-reward-source-publication";
import type { MarketingRewardSourceEvent } from "../../lib/marketing-reward-events";

type CompleteBody = zInfer<typeof webhookCompleteContract.complete.body>;
interface CompletionPublicationInput {
  readonly body: CompleteBody;
  readonly userId: string;
  readonly orgId: string;
  readonly expectedChatThreadId: string | null;
  readonly at: Date;
  readonly environment: MarketingRewardSourceEvent["environment"];
}

/** The active row is the only completion authority. Its Run has no committed
 * result yet, so every accepted output is a first publication. */
const completionRunColumns = Object.freeze({
  id: sql`${activeAgentRuns.runId}`.mapWith(activeAgentRuns.runId).as("id"),
  orgId: activeAgentRuns.orgId,
  userId: activeAgentRuns.userId,
  chatThreadId: activeAgentRuns.chatThreadId,
  // Matches the initial completion read for rows admitted before the mirror.
  status: sql`COALESCE(${activeAgentRuns.status}, 'pending')`
    .mapWith(pgTextDecoder)
    .as("status"),
  cancellationRecoveryCompleted: activeAgentRuns.cancellationRecoveryCompleted,
  triggerSource: activeAgentRuns.triggerSource,
  launchSnapshot: activeAgentRuns.launchSnapshot,
  storageMounts: activeAgentRuns.storageMounts,
  frameworkSessionId: activeAgentRuns.frameworkSessionId,
  modelProvider: activeAgentRuns.modelProvider,
  modelProviderId: activeAgentRuns.modelProviderId,
  modelProviderCredentialScope: activeAgentRuns.modelProviderCredentialScope,
  selectedModel: activeAgentRuns.selectedModel,
  modelRuntimeProvider: activeAgentRuns.modelRuntimeProvider,
  modelRuntimeModel: activeAgentRuns.modelRuntimeModel,
  runnerHostname: activeAgentRuns.runnerHostname,
  runnerId: activeAgentRuns.runnerId,
  runnerHeartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
  sandboxStartupPath: activeAgentRuns.sandboxStartupPath,
  startedAt: activeAgentRuns.startedAt,
});

function returned(columns: Readonly<Record<string, PgColumn>>) {
  return Object.entries(columns).map(([name, field]) => {
    return { path: [name], field };
  });
}

/** A rejected representation never supplies a successful empty result. */
function arrayElements(value: SQL) {
  return sql`jsonb_array_elements(CASE WHEN jsonb_typeof(${value}) = 'array' THEN ${value} ELSE '[]'::jsonb END)`;
}

function validResult(value: SQL) {
  return sql`jsonb_typeof(${value}) = 'object'
    AND (NOT (${value} ? 'framework') OR ${value}->>'framework' IN ('pi','claude-code','codex','antigravity') AND jsonb_typeof(${value}->'framework') = 'string')
    AND (NOT (${value} ? 'frameworkSessionId') OR jsonb_typeof(${value}->'frameworkSessionId') = 'string')
    AND (NOT (${value} ? 'storageOutputs') OR jsonb_typeof(${value}->'storageOutputs') = 'array'
      AND NOT EXISTS (SELECT 1 FROM ${arrayElements(sql`${value}->'storageOutputs'`)} AS item
        WHERE jsonb_typeof(item) IS DISTINCT FROM 'object'
          OR jsonb_typeof(item->'name') IS DISTINCT FROM 'string'
          OR jsonb_typeof(item->'version') IS DISTINCT FROM 'string'
          OR (item ? 'missingRootPolicy' AND (jsonb_typeof(item->'missingRootPolicy') IS DISTINCT FROM 'string' OR item->>'missingRootPolicy' NOT IN ('fail','preserveParentVersion')))))`;
}

function outputFacts(input: CompletionPublicationInput) {
  const output = input.body.completion;
  const requested = sql`${JSON.stringify(output?.storageOutputs ?? [])}::jsonb`;
  return sql`SELECT r.*,
    EXISTS (SELECT 1 FROM ${arrayElements(requested)} AS requested
      WHERE (SELECT ${count()} FROM ${arrayElements(sql`r.storage_mounts`)} AS mount
        WHERE mount->'writeback' = 'true'::jsonb AND mount->>'name' = requested->>'name') <> 1)
      OR (SELECT ${count()} FROM ${arrayElements(requested)}) <>
        (SELECT ${countDistinct(sql`requested->>'name'`)} FROM ${arrayElements(requested)} AS requested) AS unauthorized_mount,
    EXISTS (SELECT 1 FROM ${arrayElements(sql`r.storage_mounts`)} AS mount WHERE NOT (mount ? 'version')
      AND NOT EXISTS (SELECT 1 FROM ${arrayElements(requested)} AS requested
        WHERE mount->'writeback' = 'true'::jsonb AND mount->>'name' = requested->>'name')) AS missing_version,
    (SELECT COALESCE(jsonb_agg(jsonb_build_object('name',mount->'name','version',COALESCE(requested->'version',mount->'version'))
      || CASE WHEN COALESCE(requested->'missingRootPolicy',mount->'missingRootPolicy') IS NULL THEN '{}'::jsonb
        ELSE jsonb_build_object('missingRootPolicy',COALESCE(requested->'missingRootPolicy',mount->'missingRootPolicy')) END ORDER BY ord)
      FILTER (WHERE mount->'writeback' = 'true'::jsonb),'[]'::jsonb)
      FROM ${arrayElements(sql`r.storage_mounts`)} WITH ORDINALITY AS mounts(mount,ord)
      LEFT JOIN ${arrayElements(requested)} AS requested ON mount->'writeback' = 'true'::jsonb
        AND mount->>'name' = requested->>'name') AS output_storage
    FROM completion_locked_run AS r`;
}

function outputIdentity(input: CompletionPublicationInput) {
  const output = input.body.completion;
  return {
    hasOutput: output !== undefined,
    type: output?.cliAgentType ?? null,
    sessionId: output?.cliAgentSessionId ?? null,
    disposition: output?.cliAgentSessionHistoryDisposition ?? null,
    nativeSessionValid: output
      ? nativeContinuationSchema.shape.sessionId.safeParse(
          output.cliAgentSessionId,
        ).success
      : false,
  };
}

function outputDecision(input: CompletionPublicationInput) {
  const identity = outputIdentity(input);
  const matchesPiSession = sql`(${identity.sessionId}::text = COALESCE(r.framework_session_id,
    CASE WHEN r.trigger_source = 'proactive'
      THEN r.id::text ELSE COALESCE(r.chat_thread_id,r.id)::text END))`;
  return sql`SELECT r.*,
    (jsonb_build_object('storageOutputs',r.output_storage)
      || CASE WHEN r.launch_snapshot->>'framework' = ${identity.type}
        THEN jsonb_build_object('framework',${identity.type}::text,'frameworkSessionId',${identity.sessionId}::text)
        ELSE '{}'::jsonb END) AS output_result,
    CASE
      WHEN r.chat_thread_id IS DISTINCT FROM ${input.expectedChatThreadId}::uuid THEN 'retry'
      WHEN r.status NOT IN ('queued','pending','running','completed','failed','timeout','cancelled') THEN 'invalid-status'
      WHEN r.status = 'timeout' OR ${!identity.hasOutput} THEN 'ready'
      WHEN r.org_id <> ${input.orgId} THEN 'not-found'
      WHEN r.unauthorized_mount THEN 'mount'
      WHEN r.storage_mounts IS NULL THEN 'missing-mounts'
      WHEN jsonb_typeof(r.storage_mounts) IS DISTINCT FROM 'array' THEN 'invalid-data'
      WHEN r.launch_snapshot->'schemaVersion' = '5'::jsonb AND
        (${identity.disposition}::text IS DISTINCT FROM 'native_only' OR NOT ${identity.nativeSessionValid}
          OR r.launch_snapshot->>'framework' IS DISTINCT FROM ${identity.type}::text
          OR r.launch_snapshot->>'framework' = 'pi' AND ${matchesPiSession} IS NOT TRUE) THEN 'native'
      WHEN COALESCE(r.launch_snapshot->>'framework' = 'pi',false) <> ${identity.type === "pi"} THEN 'type'
      WHEN r.launch_snapshot->'schemaVersion' = '5'::jsonb AND r.framework_session_id IS NOT NULL
        AND r.framework_session_id <> ${identity.sessionId}::text THEN 'native'
      WHEN r.missing_version THEN 'invalid-version'
      ELSE 'ready' END AS decision
    FROM completion_output_facts AS r`;
}

/** Dual-write the active row's decision to the already locked agent_runs row. */
function runDualWrite(
  input: CompletionPublicationInput,
  terminalStatus: "completed" | "failed",
) {
  const output = input.body.completion;
  const eligible = sql`d.decision = 'ready' AND d.status <> 'timeout'`;
  const active = sql`d.status IN ('pending','running')`;
  const newOutput = sql`${output !== undefined} AND d.decision = 'ready'`;
  return new PgDialect().buildUpdateQuery({
    table: agentRuns,
    set: {
      // A row condition keeps the parameter's length coercion out of plan-time
      // constant folding, so rejected decisions never evaluate it.
      framework: sql`CASE WHEN ${newOutput} THEN ${sql.param(output?.cliAgentType ?? null, agentRuns.framework)} ELSE ${agentRuns.framework} END`,
      frameworkSessionId: sql`CASE WHEN ${newOutput} THEN ${sql.param(output?.cliAgentSessionId ?? null, agentRuns.frameworkSessionId)} ELSE ${agentRuns.frameworkSessionId} END`,
      result: sql`CASE WHEN ${output !== undefined} THEN d.output_result ELSE ${agentRuns.result} END`,
      lastEventSequence:
        input.body.lastEventSequence === undefined
          ? sql`${agentRuns.lastEventSequence}`
          : sql`GREATEST(COALESCE(${agentRuns.lastEventSequence},-1),${input.body.lastEventSequence})`,
      status: sql`CASE WHEN ${active} THEN ${terminalStatus} ELSE ${agentRuns.status} END`,
      completedAt: sql`CASE WHEN ${active} THEN ${sql.param(input.at, agentRuns.completedAt)}::timestamp ELSE ${agentRuns.completedAt} END`,
      failureReason: sql`CASE WHEN ${active} THEN ${terminalStatus === "failed" ? normalizeRunFailureReason(input.body.exitCode !== 0 ? input.body.failureReason : undefined) : null} ELSE ${agentRuns.failureReason} END`,
      sandboxId:
        input.body.sandboxId === undefined
          ? sql`${agentRuns.sandboxId}`
          : sql`CASE WHEN ${active} THEN ${input.body.sandboxId} WHEN d.status = 'cancelled' THEN COALESCE(${agentRuns.sandboxId},${input.body.sandboxId}) ELSE ${agentRuns.sandboxId} END`,
      cancellationRecoveryCompleted: sql`CASE WHEN d.status = 'cancelled' AND d.cancellation_recovery_completed = false THEN true ELSE ${agentRuns.cancellationRecoveryCompleted} END`,
    },
    from: sql`completion_decision AS d`,
    joins: [],
    where: and(
      eq(agentRuns.id, sql`d.id`),
      eligible,
      sql`(${output !== undefined} OR ${input.body.lastEventSequence !== undefined} OR ${active}
        OR d.status = 'cancelled' AND (d.cancellation_recovery_completed = false OR ${input.body.sandboxId !== undefined}))`,
    ),
    returning: returned({ id: agentRuns.id }),
  });
}

/** Bind the reported native session to the active Run's current Thread. */
function nativeThreadPublication(input: CompletionPublicationInput) {
  const output = input.body.completion;
  // As in the Run dual-write, keep reported values behind a row condition.
  const ready = sql`d.decision = 'ready'`;
  return new PgDialect().buildUpdateQuery({
    table: chatThreads,
    set: {
      framework: sql`CASE WHEN ${ready} THEN ${sql.param(output?.cliAgentType ?? null, chatThreads.framework)} ELSE ${chatThreads.framework} END`,
      frameworkSessionId: sql`CASE WHEN ${ready} THEN ${sql.param(output?.cliAgentSessionId ?? null, chatThreads.frameworkSessionId)} ELSE ${chatThreads.frameworkSessionId} END`,
      frameworkSessionRunId: sql`d.id`,
    },
    from: sql`completion_decision AS d`,
    joins: [],
    where: and(
      eq(chatThreads.id, sql`d.chat_thread_id`),
      eq(chatThreads.userId, sql`d.user_id`),
      eq(chatThreads.orgId, sql`d.org_id`),
      sql`d.decision = 'ready' AND d.status <> 'timeout' AND ${output !== undefined}`,
      sql`(SELECT ${count()} FROM completion_changed_run) >= 0`,
    ),
    returning: returned({ id: chatThreads.id }),
  });
}

function terminalCleanup() {
  const dialect = new PgDialect();
  return {
    diagnostics: dialect.buildDeleteQuery({
      table: agentRunConnectorDiagnosticRegistrations,
      where: sql`${agentRunConnectorDiagnosticRegistrations.runId} IN (SELECT id FROM completion_terminal_runs)`,
      returning: returned({
        runId: agentRunConnectorDiagnosticRegistrations.runId,
      }),
    }),
    slots: dialect.buildDeleteQuery({
      table: activeAgentRuns,
      where: sql`${activeAgentRuns.runId} IN (SELECT id FROM completion_decision WHERE decision = 'ready')
      AND (SELECT ${count()} FROM completion_changed_run) >= 0 AND (SELECT ${count()} FROM completion_native_thread) >= 0
      AND (SELECT ${count()} FROM completion_last_thread_run_meta) >= 0
      AND (SELECT ${count()} FROM completion_diagnostics) >= 0`,
      returning: returned({
        runId: activeAgentRuns.runId,
        orgId: activeAgentRuns.orgId,
      }),
    }),
  };
}

function workflowCompletionSource(
  input: CompletionPublicationInput,
  terminalStatus: "completed" | "failed",
) {
  return workflowRewardCompletedEventInsert(
    {
      orgId: input.orgId,
      userId: input.userId,
      runId: input.body.runId,
      occurredAt: input.at,
      environment: input.environment,
    },
    sql`${terminalStatus === "completed"} AND EXISTS (
      SELECT 1 FROM completion_decision AS d
      WHERE d.status IN ('pending','running') AND d.decision = 'ready')`,
  );
}

/** Lock-only: keep the agent_runs-before-active_agent_runs lock order shared
 * with dual-writing transitions until agent_runs stops being written. */
function completionRunLockQuery(input: CompletionPublicationInput) {
  return new QueryBuilder()
    .select({ id: agentRuns.id })
    .from(agentRuns)
    .where(
      and(
        eq(agentRuns.id, input.body.runId),
        eq(agentRuns.userId, input.userId),
      ),
    )
    .for("update");
}

/**
 * Every decision reads the locked active row; a Run whose slot is already
 * released is not found. The dual-written agent_runs row is locked first, as
 * every other transition does, and the slot DELETE stays last.
 */
export function completionPublicationPlan(input: CompletionPublicationInput) {
  const qb = new QueryBuilder();
  const runLock = qb
    .$with("completion_run_lock")
    .as(completionRunLockQuery(input));
  const locked = qb.$with("completion_locked_run").as(
    qb
      .select(completionRunColumns)
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, input.body.runId),
          eq(activeAgentRuns.userId, input.userId),
          sql`(SELECT ${count()} FROM completion_run_lock) >= 0`,
        ),
      )
      .for("update")
      .limit(1),
  );
  const output = input.body.completion;
  const terminalStatus =
    input.body.exitCode === 0 && output !== undefined ? "completed" : "failed";
  const cleanup = terminalCleanup();
  return {
    terminalStatus,
    ctes: [
      runLock,
      locked,
      qb.$with("completion_output_facts", {}).as(outputFacts(input)),
      qb.$with("completion_decision", {}).as(outputDecision(input)),
      qb
        .$with("completion_changed_run", {})
        .as(runDualWrite(input, terminalStatus)),
      qb
        .$with("completion_native_thread", {})
        .as(nativeThreadPublication(input)),
      qb
        .$with("completion_workflow_source", {})
        .as(workflowCompletionSource(input, terminalStatus)),
      qb
        .$with("completion_task_fact", {})
        .as(copyWorkflowTaskFact("completion_workflow_source")),
      qb
        .$with("completion_terminal_runs", {})
        .as(
          sql`SELECT d.id,d.org_id,d.user_id,d.model_provider_id FROM completion_decision AS d WHERE d.decision = 'ready' AND d.status IN ('pending','running')`,
        ),
      qb.$with("completion_last_thread_run_meta", {}).as(
        upsertLastThreadRunMetaSql({
          condition: sql`${activeAgentRuns.runId} IN (SELECT id FROM completion_terminal_runs)`,
          completedAt: input.at,
        }),
      ),
      qb.$with("completion_diagnostics", {}).as(cleanup.diagnostics),
      qb.$with("completion_released_slots", {}).as(cleanup.slots),
    ],
    from: locked,
    fields: {
      workflowCompletionEventId:
        sql`(SELECT id FROM completion_workflow_source)`.mapWith(
          zodDriverValueDecoder(uuid().nullable()),
        ),
      run: {
        id: locked.id,
        orgId: locked.orgId,
        status: sql`${locked.status}`.mapWith(
          zodDriverValueDecoder(runStatusSchema),
        ),
        userId: locked.userId,
        cancellationRecoveryCompleted: locked.cancellationRecoveryCompleted,
        chatThreadId: locked.chatThreadId,
        triggerSource: locked.triggerSource,
        launchSnapshot: locked.launchSnapshot,
        modelProvider: locked.modelProvider,
        modelProviderCredentialScope: locked.modelProviderCredentialScope,
        selectedModel: locked.selectedModel,
        modelRuntimeProvider: locked.modelRuntimeProvider,
        modelRuntimeModel: locked.modelRuntimeModel,
        runnerHostname: locked.runnerHostname,
        runnerId: locked.runnerId,
        runnerHeartbeatGeneration: locked.runnerHeartbeatGeneration,
        sandboxStartupPath: locked.sandboxStartupPath,
        startedAt: locked.startedAt,
      },
      decision: sql`(SELECT decision FROM completion_decision)`.mapWith(
        zodDriverValueDecoder(
          zEnum([
            "retry",
            "ready",
            "not-found",
            "mount",
            "native",
            "type",
            "missing-mounts",
            "invalid-version",
            "invalid-data",
            "invalid-status",
          ]),
        ),
      ),
      cleanupModelProviderId: locked.modelProviderId,
      outputResult:
        sql`(SELECT CASE WHEN decision = 'ready' AND status <> 'timeout' AND ${output !== undefined} THEN output_result ELSE NULL END FROM completion_decision)`.mapWith(
          zodDriverValueDecoder(runResultSchema.nullable()),
        ),
      releasedRunId:
        sql`(SELECT run_id FROM completion_released_slots)`.mapWith(
          zodDriverValueDecoder(uuid().nullable()),
        ),
      releasedOrgId:
        sql`(SELECT org_id FROM completion_released_slots)`.mapWith(
          zodDriverValueDecoder(string().nullable()),
        ),
      atomicGuard:
        sql`(CASE WHEN EXISTS (SELECT 1 FROM completion_decision WHERE decision IN ('invalid-data','invalid-status','missing-mounts','invalid-version')) OR EXISTS (SELECT 1 FROM completion_decision AS d WHERE d.decision = 'ready' AND d.status <> 'timeout' AND ${output !== undefined} AND NOT COALESCE(${validResult(sql`d.output_result`)},false)) THEN '__TX0050_INVALID_OUTPUT_STATE__' ELSE '0' END)::integer`.mapWith(
          zodDriverValueDecoder(literal(0)),
        ),
    },
  };
}
