import { apiTasks } from "@okouai/db/schema/api-task";
import { getStartedTaskFacts } from "@okouai/db/schema/get-started-task";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import { workflows } from "@okouai/db/schema/workflow";
import { and, eq, isNull, sql, type SQL } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";
import type { GetStartedTaskSourceEvent } from "../../lib/get-started-task-events";
import {
  LEGACY_TASK_EVENT_JOB_KIND,
  LEGACY_WORKFLOW_EVENT_HANDLER_VERSION,
} from "./legacy-task-job-kinds";

const WORKFLOW_TASK_SOURCE_NAMESPACE = "a2fc9d37-2b91-4ed2-a981-5c4b108ac6f1";

function workflowTaskSourceEventId(
  stage: "queued" | "run" | "completed",
  id: string,
) {
  return uuidv5(`${stage}:${id.toLowerCase()}`, WORKFLOW_TASK_SOURCE_NAMESPACE);
}

interface WorkflowSourceOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly environment: GetStartedTaskSourceEvent["environment"];
  readonly occurredAt: Date;
}

/** The actual queued-input INSERT gates the creator snapshot, independently of campaign caps. */
export function workflowTaskQueuedEventInsert(
  args: WorkflowSourceOwner & {
    readonly sourceEventId: string;
    readonly workflowId: string;
  },
  accepted: SQL,
) {
  const id = workflowTaskSourceEventId("queued", args.sourceEventId);
  const input = {
    version: 4,
    id,
    environment: args.environment,
    type: "workflow.input-queued",
    occurredAt: args.occurredAt.toISOString(),
    orgId: args.orgId,
    userId: args.userId,
    sourceEventId: args.sourceEventId,
    workflowId: args.workflowId,
  };
  return sql`INSERT INTO ${getStartedTaskFacts} (id, user_id, org_id, input)
    SELECT ${id}::uuid, ${workflows.createdBy}, ${args.orgId},
      ${JSON.stringify(input)}::jsonb || jsonb_build_object('creatorUserId', ${workflows.createdBy})
    FROM ${workflows} WHERE ${and(eq(workflows.id, args.workflowId), eq(workflows.orgId, args.orgId), isNull(workflows.officialDefinitionName))}
      AND ${accepted} RETURNING ${getStartedTaskFacts.id}`;
}

/** Primary-key lookup retains immutable provenance after Workflow/input deletion. */
export function workflowTaskRunEventInsert(
  args: WorkflowSourceOwner & {
    readonly runId: string;
    readonly sourceEventId: string;
  },
  accepted: SQL,
) {
  return linkedFactInsert(
    {
      ...args,
      stage: "run",
      type: "workflow.run-created",
      sourceId: workflowTaskSourceEventId("queued", args.sourceEventId),
    },
    accepted,
  );
}

export function workflowTaskCompletedEventInsert(
  args: WorkflowSourceOwner & { readonly runId: string },
  accepted: SQL,
) {
  return linkedFactInsert(
    {
      ...args,
      stage: "completed",
      type: "workflow.run-completed",
      sourceId: workflowTaskSourceEventId("run", args.runId),
    },
    accepted,
  );
}

function linkedFactInsert(
  args: WorkflowSourceOwner & {
    readonly stage: "run" | "completed";
    readonly type: "workflow.run-created" | "workflow.run-completed";
    readonly runId: string;
    readonly sourceId: string;
  },
  accepted: SQL,
) {
  const id = workflowTaskSourceEventId(args.stage, args.runId);
  const changes = {
    id,
    type: args.type,
    runId: args.runId,
    occurredAt: args.occurredAt.toISOString(),
  };
  return sql`INSERT INTO ${getStartedTaskFacts} (id, user_id, org_id, input)
    SELECT ${id}::uuid, previous.input->>'creatorUserId', ${args.orgId},
      previous.input || ${JSON.stringify(changes)}::jsonb
    ${linkedSource(args)}
      AND ${accepted} RETURNING ${getStartedTaskFacts.id}`;
}

function linkedSource(
  args: WorkflowSourceOwner & {
    readonly stage: "run" | "completed";
    readonly sourceId: string;
  },
) {
  return sql`FROM (
      SELECT ${getStartedTaskFacts.input} AS input FROM ${getStartedTaskFacts}
      WHERE ${and(eq(getStartedTaskFacts.id, args.sourceId), eq(getStartedTaskFacts.orgId, args.orgId))}
      UNION ALL
      SELECT ${backgroundJobs.input} AS input FROM ${backgroundJobs}
      WHERE ${and(eq(backgroundJobs.id, args.sourceId), eq(backgroundJobs.kind, LEGACY_TASK_EVENT_JOB_KIND), eq(backgroundJobs.handlerVersion, LEGACY_WORKFLOW_EVENT_HANDLER_VERSION), eq(backgroundJobs.orgId, args.orgId), eq(backgroundJobs.userId, args.userId))}
        AND NOT EXISTS (SELECT 1 FROM ${getStartedTaskFacts} WHERE ${eq(getStartedTaskFacts.id, args.sourceId)})
    ) AS previous
    WHERE previous.input->>'environment' = ${args.environment}
      AND previous.input->>'userId' = ${args.userId}
      AND previous.input->>'orgId' = ${args.orgId}
      AND previous.input->>'id' = ${args.sourceId}
      AND previous.input->>'version' = '4'
      AND previous.input->>'type' = ${args.stage === "run" ? "workflow.input-queued" : "workflow.run-created"}`;
}

// A failed Run refreshes its creation fact again. Keep that terminal receipt
// independent of the earlier admission receipt for the very same fact ID.
const admissionKind = "refresh-workflow-admission";
const terminalKind = "refresh-workflow-progress";
export const workflowProgressKinds = [admissionKind, terminalKind] as const;

function insertProgress(
  kind: (typeof workflowProgressKinds)[number],
  source: SQL,
) {
  return sql`INSERT INTO ${apiTasks} (kind, task_key)
    SELECT ${kind}, source.id::text FROM (${source}) AS source
    ON CONFLICT (kind, task_key) DO NOTHING RETURNING ${apiTasks.taskKey}`;
}

/** Only the facts actually returned by the guarded INSERT need a refresh. */
export function workflowAdmissionProgressInsert(source: string) {
  return insertProgress(
    admissionKind,
    sql`SELECT id FROM ${sql.identifier(source)}`,
  );
}

/** Only linked Workflow Runs have a creator to notify. A failure refreshes
 * the original creation fact without manufacturing a completion fact. */
export function workflowProgressInsert(
  args: WorkflowSourceOwner & { readonly runId: string },
  completed: boolean,
) {
  const sourceId = workflowTaskSourceEventId("run", args.runId);
  const source = completed
    ? sql`SELECT id FROM completion_workflow_source`
    : sql`SELECT ${sourceId}::uuid AS id
        ${linkedSource({ ...args, stage: "completed", sourceId })}
        AND EXISTS (SELECT 1 FROM completion_terminal_runs)`;
  return insertProgress(terminalKind, source);
}
