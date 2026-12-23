import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq, not, notExists, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { object, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { canonicalChatEventError } from "./canonical-chat-event-read.service";
import { canonicalChatEventAppendCtes } from "./chat-event-append.service";
import { prepareChatEvent } from "./chat-event.service";
import { publishChatThreadMessageCreated$ } from "./chat-event-publication.service";
import { calculateNextRun } from "./time-automation";
import type { WorkflowRecurringScheduleClaim } from "./workflow-automation-enqueue.service";
import { workflowAutomationSnapshotCondition } from "./workflow-automation-snapshot";
import {
  currentWorkflowAutomationBindingSql,
  type WorkflowAutomationBinding,
} from "./workflow-input-queue.service";
import { workflowScheduleHasCredits } from "./workflow-schedule-credit";
import { dispatchableWorkflowCondition } from "./workflow-visibility";

function currentSchedule(
  binding: WorkflowAutomationBinding,
  claim: WorkflowRecurringScheduleClaim,
  eligibility: SQL,
) {
  const observation = workflowAutomationSnapshotCondition(
    claim.automationSnapshot,
  );
  if (!observation) {
    throw new Error("Recurring schedule requires its source observation");
  }
  const condition = sql`${eligibility} AND ${observation} AND ${dispatchableWorkflowCondition()}
    AND ${workflowAutomations.kind} = 'schedule'
    AND ${workflowAutomations.officialBlueprintKey} IS NULL
    AND ${workflowAutomations.scheduleType} IN ('cron', 'loop')
    AND ${eq(workflowAutomations.nextRunAt, claim.scheduledAnchorAt)}`;
  return sql`workflow_current_schedule AS MATERIALIZED (${currentWorkflowAutomationBindingSql(binding, condition, "schedule-claim")})`;
}

/** Older rows stamped the fire time even on rejection. Recover only a proven launch. */
function previousCronStart({ automation }: WorkflowAutomationBinding) {
  if (automation.lastCronInputId || automation.lastCreditSkipAt) {
    return sql`${workflowAutomations.lastRunAt}`;
  }
  return sql`(SELECT ${chatEvents.createdAt} FROM ${chatEvents}
    WHERE ${eq(chatEvents.id, workflowAutomations.lastRunId)}
      AND ${eq(chatEvents.orgId, workflowAutomations.orgId)}
      AND ${eq(chatEvents.userId, workflowAutomations.ownerUserId)}
      AND ${eq(chatEvents.eventType, "input.prompt")})`;
}

export function consumeRecurringWorkflowScheduleCtes(
  binding: WorkflowAutomationBinding,
  claim: WorkflowRecurringScheduleClaim,
  eligibility: SQL,
) {
  const occurrence =
    binding.automation.scheduleType === "cron"
      ? sql`last_cron_input_id = (SELECT id FROM inserted), last_credit_skip_at = NULL,
          last_run_at = ${previousCronStart(binding)}`
      : sql`last_run_at = ${sql.param(claim.claimedAt, workflowAutomations.lastRunAt)}`;
  return [
    currentSchedule(binding, claim, eligibility),
    sql`workflow_consumed_claim AS (
      UPDATE ${workflowAutomations}
      SET next_run_at = NULL,
        pending_schedule_event_id = (SELECT id FROM inserted),
        ${occurrence},
        updated_at = ${sql.param(claim.claimedAt, workflowAutomations.updatedAt)}
      FROM workflow_current_schedule
      WHERE ${workflowAutomations.id} = workflow_current_schedule.id
      RETURNING ${workflowAutomations.id}
    )`,
  ];
}

/**
 * When credits expire in the queue, rejection writes its own notice before
 * schedule settlement. Use that durable event even if settlement is delayed.
 */
function needsCreditNotice({ automation }: WorkflowAutomationBinding) {
  if (!automation.lastCronInputId) {
    return sql`true`;
  }
  return notExists(
    new QueryBuilder()
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.revokesEventId, automation.lastCronInputId),
          eq(chatEvents.orgId, automation.orgId),
          eq(chatEvents.userId, automation.ownerUserId),
          eq(chatEvents.eventType, "input.rejected"),
          eq(canonicalChatEventError(), "insufficient_credits"),
        ),
      ),
  );
}

/** Advance a calendar slot without submitting a queued input or awarding a task. */
export const skipUnfundedCron$ = command(
  async (
    { set },
    binding: WorkflowAutomationBinding,
    claim: WorkflowRecurringScheduleClaim,
    signal: AbortSignal,
  ) => {
    const { automation, chatThreadId } = binding;
    if (automation.scheduleType !== "cron" || !automation.cronExpression) {
      throw new Error("Credit skip requires a calendar schedule");
    }
    const at = nowDate();
    const next = calculateNextRun(
      automation.cronExpression,
      automation.timezone,
      at,
    );
    // The observation includes xmin. Only the winner of the first missed
    // occurrence can advance this row and reserve a chat sequence for it.
    const checkNotice = automation.lastCreditSkipAt === null;
    const notice = checkNotice
      ? sql`, ${canonicalChatEventAppendCtes(
          [
            prepareChatEvent({
              chatThreadId,
              userId: automation.ownerUserId,
              orgId: automation.orgId,
              eventType: "output.error",
              content:
                "This scheduled workflow did not start because there were no available credits. It will try again at the next scheduled time.",
              error: "insufficient_credits",
              createdAt: at,
            }).row,
          ],
          "none",
          sql`EXISTS (SELECT 1 FROM skipped) AND ${needsCreditNotice(binding)}`,
        )}`
      : sql.empty();
    const statement = sql`WITH ${currentSchedule(binding, claim, not(workflowScheduleHasCredits(at)))},
      skipped AS (
        UPDATE ${workflowAutomations}
        SET next_run_at = ${sql.param(next, workflowAutomations.nextRunAt)},
            last_run_at = ${previousCronStart(binding)},
            last_cron_input_id = NULL,
            last_credit_skip_at = ${sql.param(claim.claimedAt, workflowAutomations.lastCreditSkipAt)},
            updated_at = ${sql.param(at, workflowAutomations.updatedAt)}
        FROM workflow_current_schedule
        WHERE ${workflowAutomations.id} = workflow_current_schedule.id
        RETURNING ${workflowAutomations.id}
      )${notice}
      SELECT ${checkNotice ? sql`(SELECT id FROM inserted)` : sql`NULL::uuid`} AS "noticeId" FROM skipped`;
    const db = set(writeDb$);
    const [skipped] = parseRawRows(
      object({ noticeId: uuid().nullable() }),
      await db.execute(statement),
    );
    signal.throwIfAborted();
    if (skipped?.noticeId) {
      await set(
        publishChatThreadMessageCreated$,
        {
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          threadId: chatThreadId,
        },
        signal,
      );
    }
    return skipped !== undefined;
  },
);
