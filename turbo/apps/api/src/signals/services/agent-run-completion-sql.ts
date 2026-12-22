import { lastThreadRunMeta as meta } from "@okouai/db/schema/last-thread-run-meta";
import { runDiagnostics } from "@okouai/db/schema/run-diagnostic";
import {
  runResultSchema,
  runStatusSchema,
} from "@okouai/api-contracts/contracts/runs";
import { webhookCompleteContract } from "@okouai/api-contracts/contracts/webhooks";
import { MEMORY_ARTIFACT_NAME } from "@okouai/core/storage-names";
import { upsertLastThreadRunMetaSql } from "@okouai/db/operations/last-thread-run-meta";
import { apiTasks } from "@okouai/db/schema/api-task";
import { sealContinuation } from "./api-continuation-input";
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
  pgBooleanDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { terminalChatEventPlan, type ChatFailure } from "./run-terminal-chat";
import type { TerminalChatRunInputContextType } from "./chat-run-state-read.service";
import {
  workflowProgressInsert,
  workflowTaskCompletedEventInsert,
} from "./workflow-task-events";
import type { GetStartedTaskSourceEvent } from "../../lib/get-started-task-events";

type CompleteBody = zInfer<typeof webhookCompleteContract.complete.body>;
interface CompletionPublicationInput {
  readonly body: CompleteBody;
  readonly snapshot: {
    readonly triggerSource: string | null;
    readonly modelProvider: string | null;
    readonly modelRuntimeProvider: string | null;
    readonly selectedModel: string | null;
    readonly autonomyBudget: number | null;
    readonly failureReason: string | null;
  };
  readonly userId: string;
  readonly orgId: string;
  readonly expectedChatThreadId: string | null;
  readonly contextType: TerminalChatRunInputContextType;
  readonly failure?: ChatFailure;
  readonly at: Date;
  readonly environment: GetStartedTaskSourceEvent["environment"];
}

/** The active row is the only completion authority. Its Run has no committed
 * result yet, so every accepted output is a first publication. */
const completionRunColumns = Object.freeze({
  id: sql`${activeAgentRuns.runId}`.mapWith(activeAgentRuns.runId).as("id"),
  orgId: activeAgentRuns.orgId,
  userId: activeAgentRuns.userId,
  chatThreadId: activeAgentRuns.chatThreadId,
  status: activeAgentRuns.status,
  cancellationRecoveryCompleted: activeAgentRuns.cancellationRecoveryCompleted,
  triggerSource: activeAgentRuns.triggerSource,
  launchSnapshot: activeAgentRuns.launchSnapshot,
  storageMounts: activeAgentRuns.storageMounts,
  modelProvider: activeAgentRuns.modelProvider,
  modelProviderId: activeAgentRuns.modelProviderId,
  modelProviderCredentialScope: activeAgentRuns.modelProviderCredentialScope,
  selectedModel: activeAgentRuns.selectedModel,
  modelRuntimeProvider: activeAgentRuns.modelRuntimeProvider,
  modelRuntimeModel: activeAgentRuns.modelRuntimeModel,
  runnerGroup: activeAgentRuns.runnerGroup,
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

function outputDecision(input: CompletionPublicationInput) {
  return sql`SELECT r.*,
    jsonb_build_object('storageOutputs',r.output_storage) AS output_result,
    CASE
      WHEN r.chat_thread_id IS DISTINCT FROM ${input.expectedChatThreadId}::uuid THEN 'retry'
      WHEN r.status NOT IN ('queued','pending','running','completed','failed','timeout','cancelled') THEN 'invalid-status'
      WHEN r.status = 'timeout' OR ${input.body.completion === undefined} THEN 'ready'
      WHEN r.org_id <> ${input.orgId} THEN 'not-found'
      WHEN r.unauthorized_mount THEN 'mount'
      WHEN r.storage_mounts IS NULL THEN 'missing-mounts'
      WHEN jsonb_typeof(r.storage_mounts) IS DISTINCT FROM 'array' THEN 'invalid-data'
      WHEN r.missing_version THEN 'invalid-version'
      ELSE 'ready' END AS decision
    FROM completion_output_facts AS r`;
}

function publishDiagnostics(
  qb: QueryBuilder,
  input: CompletionPublicationInput,
) {
  if (!input.body.diagnostics) {
    return [];
  }
  const write = new PgDialect().buildInsertQuery({
    table: runDiagnostics,
    select: true,
    values: sql`SELECT d.id, d.chat_thread_id,
        ${sql.param(input.at, runDiagnostics.completedAt)},
        ${sql.param(input.body.diagnostics, runDiagnostics.payload)}
      FROM completion_decision AS d
      WHERE d.decision = 'ready' AND d.status IN ('pending','running')
        AND d.chat_thread_id IS NOT NULL AND d.org_id = ${input.orgId}`,
    onConflict: sql`do nothing`,
  });
  return [qb.$with("completion_run_diagnostics", {}).as(write)];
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
      AND (SELECT ${count()} FROM completion_last_thread_run_meta) >= 0
      AND (SELECT ${count()} FROM completion_diagnostics) >= 0`,
      returning: returned({
        runId: activeAgentRuns.runId,
        orgId: activeAgentRuns.orgId,
      }),
    }),
  };
}

// Only the locked transition winner may admit delivery and settlement.
// Separate receipts so an ambiguous provider send never blocks billing.
function completionTasks(
  input: CompletionPublicationInput,
  marker: { id: string; message?: string } | null,
) {
  const values = (["terminal-delivery", "terminal-settlement"] as const).map(
    (kind) => {
      const job = sealContinuation({
        kind,
        runId: input.body.runId,
        orgId: input.orgId,
        userId: input.userId,
        chatThreadId: input.expectedChatThreadId,
        status: input.failure ? "failed" : "completed",
        completedAt: input.at,
        marker,
        lastEventSequence: input.body.lastEventSequence ?? null,
        ...input.snapshot,
      });
      return sql`(${job.kind}::text, ${job.taskKey}::text, ${job.encryptedInput}::text, ${job.availableAt})`;
    },
  );
  return sql`INSERT INTO ${apiTasks} (kind, task_key, encrypted_input, available_at)
    SELECT * FROM (VALUES ${sql.join(values, sql`, `)}) AS jobs
    WHERE EXISTS (SELECT 1 FROM completion_terminal_runs)
    ON CONFLICT (kind, task_key) DO NOTHING RETURNING ${apiTasks.taskKey}`;
}

function workflowCompletionCtes(
  qb: QueryBuilder,
  input: CompletionPublicationInput,
) {
  const completed =
    input.body.exitCode === 0 && input.body.completion !== undefined;
  const workflow = {
    orgId: input.orgId,
    userId: input.userId,
    runId: input.body.runId,
    occurredAt: input.at,
    environment: input.environment,
  };
  return [
    qb
      .$with("completion_workflow_source", {})
      .as(
        workflowTaskCompletedEventInsert(
          workflow,
          sql`${completed} AND EXISTS (SELECT 1 FROM completion_terminal_runs)`,
        ),
      ),
    qb
      .$with("completion_progress", {})
      .as(workflowProgressInsert(workflow, completed)),
  ];
}

/**
 * Every decision reads the locked active row; a Run whose slot is already
 * released is not found. The slot DELETE stays last.
 */
export function completionPublicationPlan(input: CompletionPublicationInput) {
  const qb = new QueryBuilder();
  const locked = qb.$with("completion_locked_run").as(
    qb
      .select(completionRunColumns)
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, input.body.runId),
          eq(activeAgentRuns.userId, input.userId),
        ),
      )
      .for("update")
      .limit(1),
  );
  const output = input.body.completion;
  const memoryOutput = output?.storageOutputs?.find((item) => {
    return item.name === MEMORY_ARTIFACT_NAME;
  });
  const marker = terminalChatEventPlan({
    runId: input.body.runId,
    chatThreadId: input.expectedChatThreadId,
    at: input.at,
    terminalRuns: sql`completion_terminal_runs`,
    contextType: input.contextType,
    failure: input.failure,
  });
  const cleanup = terminalCleanup();
  return {
    ctes: [
      locked,
      qb.$with("completion_output_facts", {}).as(outputFacts(input)),
      qb.$with("completion_decision", {}).as(outputDecision(input)),
      qb
        .$with("completion_terminal_runs", {})
        .as(
          sql`SELECT d.id,d.org_id,d.user_id,d.model_provider_id,d.chat_thread_id,d.trigger_source FROM completion_decision AS d WHERE d.decision = 'ready' AND d.status IN ('pending','running')`,
        ),
      ...workflowCompletionCtes(qb, input),
      qb
        .$with("completion_tasks", {})
        .as(completionTasks(input, marker.marker)),
      ...marker.ctes,
      ...publishDiagnostics(qb, input),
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
    marker: marker.marker,
    fields: {
      terminalSeqId: marker.seqId,
      runnerGroup: locked.runnerGroup,
      ...(input.body.finalActivityFollows
        ? {
            provisionalActivity: sql`(SELECT ${meta.activity} FROM ${meta}
            WHERE ${meta.chatThreadId} = ${input.expectedChatThreadId}::uuid
            AND ${meta.userId} = ${input.userId} AND ${meta.orgId} = ${input.orgId})`.mapWith(
              meta.activity,
            ),
          }
        : {}),
      // An unchanged writeback returns its mount version. Only use this
      // comparison to skip work, never as proof of publication.
      memoryChanged: (memoryOutput
        ? sql`(${locked.storageMounts} @> ${JSON.stringify([{ name: memoryOutput.name, version: memoryOutput.version }])}::jsonb) IS FALSE`
        : sql`false`
      ).mapWith(pgBooleanDecoder),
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
