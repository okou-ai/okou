import { getStartedTaskFacts } from "@okouai/db/schema/get-started-task";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import { workflows } from "@okouai/db/schema/workflow";
import { and, eq, isNull, sql, type SQL } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";
import type { MarketingRewardSourceEvent } from "../../lib/marketing-reward-events";
import {
  MARKETING_REWARD_EVENT_JOB_KIND,
  MARKETING_REWARD_WORKFLOW_EVENT_HANDLER_VERSION,
} from "./marketing-reward-event-publication";

const WORKFLOW_REWARD_SOURCE_NAMESPACE = "a2fc9d37-2b91-4ed2-a981-5c4b108ac6f1";

export function workflowRewardSourceEventId(
  stage: "queued" | "run" | "completed",
  id: string,
) {
  return uuidv5(
    `${stage}:${id.toLowerCase()}`,
    WORKFLOW_REWARD_SOURCE_NAMESPACE,
  );
}

interface WorkflowSourceOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly environment: MarketingRewardSourceEvent["environment"];
  readonly occurredAt: Date;
}

/** The actual queued-input INSERT gates the creator snapshot, independently of campaign caps. */
export function workflowRewardQueuedEventInsert(
  args: WorkflowSourceOwner & {
    readonly sourceEventId: string;
    readonly workflowId: string;
  },
  accepted: SQL,
) {
  const id = workflowRewardSourceEventId("queued", args.sourceEventId);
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
export function workflowRewardRunEventInsert(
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
      sourceId: workflowRewardSourceEventId("queued", args.sourceEventId),
    },
    accepted,
  );
}

export function workflowRewardCompletedEventInsert(
  args: WorkflowSourceOwner & { readonly runId: string },
  accepted: SQL,
) {
  return linkedFactInsert(
    {
      ...args,
      stage: "completed",
      type: "workflow.run-completed",
      sourceId: workflowRewardSourceEventId("run", args.runId),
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
  const id = workflowRewardSourceEventId(args.stage, args.runId);
  const changes = {
    id,
    type: args.type,
    runId: args.runId,
    occurredAt: args.occurredAt.toISOString(),
  };
  return sql`INSERT INTO ${getStartedTaskFacts} (id, user_id, org_id, input)
    SELECT ${id}::uuid, previous.input->>'creatorUserId', ${args.orgId},
      previous.input || ${JSON.stringify(changes)}::jsonb
    FROM (
      SELECT ${getStartedTaskFacts.input} AS input FROM ${getStartedTaskFacts}
      WHERE ${and(eq(getStartedTaskFacts.id, args.sourceId), eq(getStartedTaskFacts.orgId, args.orgId))}
      UNION ALL
      SELECT ${backgroundJobs.input} AS input FROM ${backgroundJobs}
      WHERE ${and(eq(backgroundJobs.id, args.sourceId), eq(backgroundJobs.kind, MARKETING_REWARD_EVENT_JOB_KIND), eq(backgroundJobs.handlerVersion, MARKETING_REWARD_WORKFLOW_EVENT_HANDLER_VERSION), eq(backgroundJobs.orgId, args.orgId), eq(backgroundJobs.userId, args.userId))}
        AND NOT EXISTS (SELECT 1 FROM ${getStartedTaskFacts} WHERE ${eq(getStartedTaskFacts.id, args.sourceId)})
    ) AS previous
    WHERE previous.input->>'environment' = ${args.environment}
      AND previous.input->>'userId' = ${args.userId}
      AND previous.input->>'orgId' = ${args.orgId}
      AND previous.input->>'id' = ${args.sourceId}
      AND previous.input->>'version' = '4'
      AND previous.input->>'type' = ${args.stage === "run" ? "workflow.input-queued" : "workflow.run-created"}
      AND ${accepted} RETURNING ${getStartedTaskFacts.id}`;
}
