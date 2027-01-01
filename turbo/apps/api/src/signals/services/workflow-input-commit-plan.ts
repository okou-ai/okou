import { workflowTaskQueuedEventInsert } from "./workflow-task-events";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";

import { chatAutomationContext } from "@okouai/db/schema/chat-automation-context";
import { chatEvents } from "@okouai/db/schema/chat-event";

import { DrizzleQueryError, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { number, object, uuid } from "zod";
import {
  canonicalChatEventInputQueries,
  canonicalChatEventInsertSql,
  type PreparedChatEventRow,
} from "./chat-event-append.service";
import { executionHasCreditsSql } from "./execution-credit-balance.service";
import {
  pendingWorkflowAutomationInputCondition,
  pendingWorkflowScheduleContextCondition,
  type workflowAutomationQueueEventPlan,
  type WorkflowScheduleClaim,
} from "./workflow-automation-enqueue.service";
import { priorGoogleEventCreditNotice } from "./workflow-automation-queue-revocation.service";
import type {
  WorkflowAutomationBinding,
  WorkflowSourceAdmissionPlan,
} from "./workflow-input-queue.service";

import { workflowScheduleHasCredits } from "./workflow-schedule-credit";
import { consumeWorkflowScheduleCtes } from "./workflow-schedule-queue.service";

export const workflowInputCommitRowSchema = object({
  eventId: uuid().nullable(),
  getStartedTaskEventId: uuid().nullable(),
  tickCount: number().int().nonnegative(),
  guard: number().int(),
});

/** One input plus SQL-discovered revocations share the existing sequence row. */
function workflowInputCtes(
  row: PreparedChatEventRow,
  additionalInput: SQL,
  eligibility?: SQL,
) {
  const queries = canonicalChatEventInputQueries([row], eligibility);
  return sql`input AS MATERIALIZED (${queries.input} ${additionalInput}),
    counts AS MATERIALIZED (${queries.counts}),
    reserved AS (${queries.reserved})`;
}

/**
 * Materialize unrevoked automation inputs before joining `chat_automation_context`
 * so the common 0-pending-tick case never probes historical context rows.
 */
function pendingTicksCtes(args: {
  readonly chatThreadId: string;
  readonly automationId: string;
  readonly eventId: string;
}) {
  const unrevoked = new QueryBuilder()
    .select({
      id: chatEvents.id,
      createdAt: chatEvents.createdAt,
      contextType: chatEvents.contextType,
      contextId: chatEvents.contextId,
      seqId: chatEvents.seqId,
    })
    .from(chatEvents)
    .where(pendingWorkflowAutomationInputCondition(args))
    .getSQL();
  return [
    sql`workflow_unrevoked_automation_inputs AS MATERIALIZED (${unrevoked})`,
    sql`workflow_pending_ticks AS MATERIALIZED (
      SELECT target.id, target.created_at, target.context_type, target.context_id, target.seq_id
      FROM workflow_unrevoked_automation_inputs AS target
      INNER JOIN ${chatAutomationContext}
        ON ${chatAutomationContext.id} = target.context_id
      WHERE ${pendingWorkflowScheduleContextCondition(args.automationId)}
      ORDER BY target.seq_id ASC
    )`,
  ];
}

/** Match the existing JS Date truncation and one-millisecond revoke ordering. */
function pendingTickInputSql(
  chatThreadId: string,
  userId: string | null | undefined,
  orgId: string | null | undefined,
  currentTime: Date,
) {
  return sql`SELECT gen_random_uuid(), ${chatThreadId}::uuid,
    ${userId ?? null}::text, ${orgId ?? null}::text, NULL::integer, NULL::boolean,
    NULL::boolean AS "firebaseTestLab",
    NULL::uuid, target.id, 'control.revoke', NULL::jsonb, NULL::jsonb,
    NULL::text, NULL::uuid[], target.context_type, target.context_id,
    NULL::integer, NULL::text,
    greatest(${currentTime.toISOString()}::timestamp,
      date_trunc('milliseconds', target.created_at) + interval '1 millisecond'),
    row_number() OVER (ORDER BY target.seq_id)::integer
    FROM workflow_pending_ticks AS target`;
}

/**
 * The queue event, receipts, claim, model events and queue row have one statement
 * rollback boundary. A tagged conversion error rolls back every CTE on a lost
 * admission; only this owner's exact marker is translated to a business result.
 */
export function workflowInputCommitSql(args: {
  readonly plan: ReturnType<typeof workflowAutomationQueueEventPlan>;
  readonly source: WorkflowSourceAdmissionPlan;
  readonly replacePendingTicks: boolean;
  readonly automationId: string;
  readonly currentTime: Date;
  readonly scheduleClaim?: {
    readonly binding: WorkflowAutomationBinding;
    readonly claim: WorkflowScheduleClaim;
  };
  readonly queueStatement: SQL;
  readonly replacement?: SQL;
  readonly rewardSource: Parameters<typeof workflowTaskQueuedEventInsert>[0];
}) {
  const { plan, source, currentTime } = args;
  const chatThreadId = plan.context.chatThreadId;
  const accepted = sql`EXISTS (SELECT 1 FROM inserted)`;
  // Keep the source's receipt and binding checks on a skip, but reserve no
  // chat sequence and enqueue no work that could run after a later renewal.
  const notice = isAutoSelectedModel(plan.row.modelSelection?.selectedModel)
    ? priorGoogleEventCreditNotice(plan.context)
    : undefined;
  const eligibility = notice
    ? sql`CASE WHEN ${executionHasCreditsSql(new QueryBuilder(), args.rewardSource, currentTime)}
        THEN true ELSE NOT ${notice} END`
    : undefined;
  const ctes: SQL[] = [];
  if (args.replacePendingTicks) {
    ctes.push(
      ...pendingTicksCtes({
        chatThreadId,
        automationId: args.automationId,
        eventId: plan.row.id,
      }),
    );
  }
  ctes.push(
    workflowInputCtes(
      plan.row,
      args.replacePendingTicks
        ? sql`UNION ALL ${pendingTickInputSql(chatThreadId, plan.row.userId, plan.row.orgId, currentTime)}`
        : sql.empty(),
      eligibility,
    ),
  );
  ctes.push(
    sql`inserted AS (${canonicalChatEventInsertSql(plan.conflict, {
      eligibility: sql`input.ordinal = 0`,
      sequenceOffset: sql`input.ordinal + 1`,
    })})`,
  );
  const context = plan.context;
  ctes.push(sql`workflow_context AS (
    INSERT INTO ${chatAutomationContext} (
      id, chat_thread_id, automation_id, workflow_name, event_type,
      event_payload, connector_source_id, trigger_brief, created_at
    ) SELECT ${context.id}::uuid, ${context.chatThreadId}::uuid,
      ${context.automationId}::uuid, ${context.workflowName}, ${context.eventType},
      ${sql.param(context.eventPayload, chatAutomationContext.eventPayload)},
      ${context.connectorSourceId}::uuid, ${context.triggerBrief},
      ${sql.param(context.createdAt, chatAutomationContext.createdAt)}
    FROM inserted ON CONFLICT DO NOTHING RETURNING id
  )`);
  const guards = [
    sql`WHEN EXISTS (SELECT 1 FROM input) AND NOT (${accepted}) THEN '__TX0333_V1_DUPLICATE__'`,
  ];
  if (args.scheduleClaim) {
    const { binding, claim } = args.scheduleClaim;
    ctes.push(
      ...consumeWorkflowScheduleCtes(
        binding,
        claim,
        // One-time inputs retain their admission-time credit rejection.
        binding.automation.scheduleType !== "once" &&
          isAutoSelectedModel(plan.row.modelSelection?.selectedModel)
          ? sql`${accepted} AND ${workflowScheduleHasCredits(currentTime)}`
          : accepted,
      ),
    );
    guards.push(
      sql`WHEN NOT EXISTS (SELECT 1 FROM workflow_consumed_claim) THEN '__TX0333_V1_SCHEDULE__'`,
    );
  }
  if (args.replacePendingTicks) {
    ctes.push(
      sql`workflow_revoked_ticks AS (${canonicalChatEventInsertSql("any", {
        eligibility: sql`input.ordinal > 0 AND ${accepted}`,
        sequenceOffset: sql`input.ordinal + 1`,
      })})`,
    );
  }
  for (const [index, step] of source.steps.entries()) {
    ctes.push(...(step.precedingCtes ?? []));
    const name = sql.identifier(`workflow_source_${String(index)}`);
    ctes.push(sql`${name} AS (${step.statement})`);
    if (step.failure) {
      guards.push(
        sql`WHEN NOT EXISTS (SELECT 1 FROM ${name}) THEN ${`__TX0333_V1_SOURCE_${String(index)}__`}`,
      );
    }
  }
  if (args.replacement) {
    ctes.push(args.replacement);
  }
  ctes.push(sql`workflow_queued AS (${args.queueStatement})`);
  ctes.push(
    sql`workflow_task_source AS (${workflowTaskQueuedEventInsert(args.rewardSource, accepted)})`,
  );
  return sql`WITH ${sql.join(ctes, sql`, `)}
    SELECT (SELECT id FROM inserted) AS "eventId",
      (SELECT id FROM workflow_task_source) AS "getStartedTaskEventId",
      ${args.replacePendingTicks ? sql`(SELECT count(*)::integer FROM workflow_pending_ticks)` : sql`0`} AS "tickCount",
      (CASE ${sql.join(guards, sql` `)} ELSE '0' END)::integer AS guard`;
}

export function workflowInputRollbackReason(error: unknown) {
  if (
    !(error instanceof DrizzleQueryError) ||
    typeof error.cause !== "object" ||
    error.cause === null ||
    !("code" in error.cause) ||
    error.cause.code !== "22P02" ||
    !("message" in error.cause) ||
    typeof error.cause.message !== "string"
  ) {
    return null;
  }
  return (
    /^invalid input syntax for type integer: "__TX0333_V1_(DUPLICATE|SCHEDULE|SOURCE_\d+)__"$/.exec(
      error.cause.message,
    )?.[1] ?? null
  );
}
