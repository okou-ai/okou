import type { WorkflowAutomationSnapshot } from "./workflow-automation-snapshot";
import type { TriggerSource } from "@okouai/api-contracts/contracts/logs";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { chatAutomationContext } from "@okouai/db/schema/chat-automation-context";
import {
  chatEventRunlessInputPredicate,
  chatEvents,
} from "@okouai/db/schema/chat-event";
import {
  and,
  eq,
  exists,
  isNull,
  lte,
  ne,
  notExists,
  or,
  sql,
} from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import type { PreparedChatEventRow } from "./chat-event-append.service";
import { pendingThreadInputWatermarkCondition } from "./chat-queued-event.service";
import { randomUUID } from "node:crypto";
import type { ApiDispatchTimingCollector } from "./api-dispatch-timing.service";
import { prepareChatEvent } from "./chat-event.service";
import type { ChatInputModelSelection } from "@okouai/api-contracts/contracts/chat-input-model";
import {
  createUserMessageDocument,
  withChatRunSourceAnnotation,
  type ChatRunSourceAnnotation,
} from "./chat-user-message.service";
import type {
  WorkflowAutomationContext,
  WorkflowAutomationEventPayload,
  WorkflowAutomationEventType,
} from "./workflow-automation-context.service";
import type { WorkflowQueueReceipt } from "./workflow-input-queue.service";
import type { GmailQueueSource } from "./workflow-gmail-queue.service";
import type { GoogleCalendarQueueSource } from "./workflow-google-calendar-queue.service";
import type { GoogleFormsQueueSource } from "./workflow-google-forms-queue.service";
import type { GoogleMeetQueueSource } from "./workflow-google-meet-queue.service";
import type { NotionQueueSource } from "./workflow-notion-queue.service";

export type WorkflowQueueSourcePlan =
  | WorkflowQueueReceipt
  | { readonly kind: "gmail"; readonly source: GmailQueueSource }
  | {
      readonly kind: "google-calendar";
      readonly source: GoogleCalendarQueueSource;
    }
  | { readonly kind: "google-forms"; readonly source: GoogleFormsQueueSource }
  | { readonly kind: "google-meet"; readonly source: GoogleMeetQueueSource }
  | { readonly kind: "notion"; readonly source: NotionQueueSource };

export type AutomationRow = typeof workflowAutomations.$inferSelect;

export type RunWorkflowAutomationResult =
  | { readonly kind: "skipped" }
  | {
      readonly kind: "enqueued";
      readonly scheduleOccurrence?: "claimed" | "superseded";
    };

export interface RunWorkflowAutomationNowArgs {
  readonly automation: AutomationRow;
  readonly chatThreadId: string;
  readonly automationContext: WorkflowAutomationContext;
  /** Stable ingress identity when a source callback may retry the same event. */
  readonly queueEventId?: string;
  readonly apiStartTime: number;
  readonly chatRunSource?: ChatRunSourceAnnotation;
  /** Resolved source autonomy budget (0..128) for agent-delegated automation triggers. */
  readonly sourceAutonomyBudget?: number;
  /** Exact member connector that durably delivered this provider event. */
  readonly connectorSourceId?: string;
  // Display-only trigger summary used by workflow annotations and run history.
  readonly triggerBrief?: string;
  readonly triggerSource?: TriggerSource;
  /**
   * Automated schedule ticks replace this automation's still-pending tick.
   * Explicit manual runs set this false so every user action remains a
   * distinct queue item.
   */
  readonly replacePendingScheduleTick?: boolean;
  /**
   * Source transition committed in the same transaction as the queue event.
   * Plain source facts are never serialized into the durable queue payload.
   */
  readonly sourcePlan?: WorkflowQueueSourcePlan;
  /** The observed user schedule slot to consume with its queue event. */
  readonly scheduleClaim?: WorkflowScheduleClaim;
  readonly timing?: ApiDispatchTimingCollector;
}

export function scheduleTriggerContext(args: {
  readonly automation: AutomationRow;
  readonly workflowName: string;
  readonly firedAt: Date;
}): WorkflowAutomationContext {
  const firedAt = args.firedAt.toISOString();
  return {
    workflowName: args.workflowName,
    eventType: "schedule",
    event: {
      automationId: args.automation.id,
      trigger: "schedule",
      scheduleType: args.automation.scheduleType,
      cronExpression: args.automation.cronExpression,
      intervalSeconds: args.automation.intervalSeconds,
      atTime: args.automation.atTime,
      timezone: args.automation.timezone,
      firedAt,
    },
  };
}

export interface WorkflowScheduleClaim {
  readonly scheduledAnchorAt: Date;
  readonly claimedAt: Date;
  readonly automationSnapshot: WorkflowAutomationSnapshot | undefined;
}

export class ScheduleOccurrenceUnavailableError extends Error {
  constructor() {
    super("Schedule occurrence is no longer available for admission");
    this.name = "ScheduleOccurrenceUnavailableError";
  }
}

interface WorkflowAutomationQueueEventArgs {
  readonly modelSelection: ChatInputModelSelection;
  readonly automation: typeof workflowAutomations.$inferSelect;
  readonly queueEventId?: string;
  readonly workflowName: string;
  readonly displayPrompt: string;
  readonly chatRunSource?: ChatRunSourceAnnotation;
  readonly sourceAutonomyBudget?: number;
  readonly workflowAutomationEventType?: WorkflowAutomationEventType;
  readonly workflowAutomationEventPayload?: WorkflowAutomationEventPayload;
  readonly connectorSourceId?: string;
  readonly chatThreadId: string;
  readonly triggerBrief: string | undefined;
  readonly displayName: string | null;
}

/** Prepare the immutable event and context before entering the SQL-only owner. */
export function workflowAutomationQueueEventPlan(
  args: WorkflowAutomationQueueEventArgs,
) {
  const { automation } = args;
  const automationUserMessage = createUserMessageDocument({
    text: args.displayPrompt,
    nonContentPart: {
      type: "automation",
      workflowName: args.displayName?.trim() || args.workflowName,
      workflowId: automation.workflowId,
      ...(args.triggerBrief === undefined
        ? {}
        : { automationBrief: args.triggerBrief }),
    },
  });
  const userMessage = args.chatRunSource
    ? withChatRunSourceAnnotation(automationUserMessage, args.chatRunSource)
    : automationUserMessage;
  const values = {
    id: args.queueEventId ?? randomUUID(),
    chatThreadId: args.chatThreadId,
    userId: automation.ownerUserId,
    orgId: automation.orgId,
    ...(args.sourceAutonomyBudget === undefined
      ? {}
      : { autonomyBudget: args.sourceAutonomyBudget }),
    eventType: "input.automation" as const,
    modelSelection: args.modelSelection,
    content: null,
    userMessage,
    runId: null,
    automationId: automation.id,
    workflowName: args.workflowName,
    workflowAutomationEventType: args.workflowAutomationEventType,
    workflowAutomationEventPayload: args.workflowAutomationEventPayload,
    connectorSourceId: args.connectorSourceId,
    triggerBrief: args.triggerBrief ?? null,
  };
  const event = prepareChatEvent(values);
  return {
    row: event.row,
    context: {
      id: event.row.id,
      chatThreadId: args.chatThreadId,
      automationId: automation.id,
      workflowName: args.workflowName,
      eventType: args.workflowAutomationEventType ?? null,
      eventPayload: args.workflowAutomationEventPayload ?? null,
      connectorSourceId: args.connectorSourceId ?? null,
      triggerBrief: args.triggerBrief ?? null,
      createdAt: event.row.createdAt,
    },
    conflict:
      args.queueEventId === undefined ? ("none" as const) : ("id" as const),
  };
}

/** Earlier manual runs can move the next time without changing these settings. */
export function manualRunSchedule(automation: AutomationRow) {
  return {
    scheduleType: automation.scheduleType,
    cronExpression: automation.cronExpression,
    intervalSeconds: automation.intervalSeconds,
    timezone: automation.timezone,
    atTime: automation.atTime?.toISOString() ?? null,
  };
}

/** A manual Run may advance only the same idle recurrence it was requested for. */
export function manualRecurrenceCondition(
  automation: AutomationRow,
  inputId: string | null,
  runId: string,
) {
  if (inputId === null) {
    return sql`false`;
  }
  const schedule = sql.param(
    manualRunSchedule(automation),
    chatAutomationContext.eventPayload,
  );
  return and(
    // The launch records both timestamps together. An edit during the run
    // changes updatedAt even when the owner restores the original settings.
    eq(workflowAutomations.lastRunId, runId),
    eq(workflowAutomations.lastRunAt, workflowAutomations.updatedAt),
    exists(
      new QueryBuilder()
        .select({ id: chatAutomationContext.id })
        .from(chatAutomationContext)
        .where(
          and(
            eq(chatAutomationContext.id, inputId),
            eq(chatAutomationContext.automationId, automation.id),
            sql`${chatAutomationContext.eventPayload} -> 'schedule' = ${schedule}`,
          ),
        ),
    ),
  );
}

/** Recheck ownership after the Runner handoff, including an edit during dispatch. */
export function onceScheduleInputCondition(inputId: string) {
  const requested = sql`${chatAutomationContext.eventPayload} -> 'schedule'`;
  // Keep the request-time check for old API inputs until those queues drain
  // and the older writers are no longer serving or eligible for rollback.
  const manual = and(
    eq(chatAutomationContext.eventType, "manual"),
    or(
      isNull(requested),
      and(
        sql`(${requested} ->> 'atTime')::timestamp = ${workflowAutomations.atTime}`,
        sql`${requested} ->> 'timezone' = ${workflowAutomations.timezone}`,
      ),
    ),
  );
  return and(
    eq(workflowAutomations.scheduleType, "once"),
    or(
      eq(workflowAutomations.pendingScheduleEventId, inputId),
      // Run now and pre-upgrade ticks have no marker. They may consume the
      // original schedule only while no newer edit or input owns it.
      and(
        isNull(workflowAutomations.pendingScheduleEventId),
        exists(
          new QueryBuilder()
            .select({ id: chatAutomationContext.id })
            .from(chatAutomationContext)
            .where(
              and(
                eq(chatAutomationContext.id, inputId),
                eq(chatAutomationContext.automationId, workflowAutomations.id),
                lte(
                  workflowAutomations.updatedAt,
                  chatAutomationContext.createdAt,
                ),
                or(manual, isNull(workflowAutomations.nextRunAt)),
              ),
            ),
        ),
      ),
    ),
  );
}

export function pendingWorkflowAutomationInputCondition(args: {
  readonly chatThreadId: string;
  readonly eventId: string;
}) {
  const revoker = alias(chatEvents, "workflow_tick_revoker");
  return and(
    eq(chatEvents.chatThreadId, args.chatThreadId),
    chatEventRunlessInputPredicate(chatEvents.runId, chatEvents.eventType),
    eq(chatEvents.eventType, "input.automation"),
    eq(chatEvents.contextType, "automation"),
    pendingThreadInputWatermarkCondition(args.chatThreadId),
    ne(chatEvents.id, args.eventId),
    notExists(
      new QueryBuilder()
        .select({ id: revoker.id })
        .from(revoker)
        .where(eq(revoker.revokesEventId, chatEvents.id)),
    ),
  );
}

export function pendingWorkflowScheduleContextCondition(automationId: string) {
  return and(
    eq(chatAutomationContext.automationId, automationId),
    or(
      isNull(chatAutomationContext.eventType),
      ne(chatAutomationContext.eventType, "manual"),
    ),
  );
}

/** Every target is an unconsumed input. Preserve its immutable context edge. */
export function workflowScheduleRevocationRows(args: {
  readonly chatThreadId: string;
  readonly targets: readonly Pick<
    typeof chatEvents.$inferSelect,
    "id" | "createdAt" | "contextType" | "contextId"
  >[];
  readonly currentTime: Date;
}): readonly PreparedChatEventRow[] {
  return args.targets.map((target) => {
    return {
      id: randomUUID(),
      chatThreadId: args.chatThreadId,
      eventType: "control.revoke",
      runId: null,
      payload: null,
      createdAt: new Date(
        Math.max(args.currentTime.getTime(), target.createdAt.getTime() + 1),
      ),
      revokesEventId: target.id,
      contextType: target.contextType,
      contextId: target.contextId,
    };
  });
}
