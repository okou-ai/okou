import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq, inArray, isNotNull, isNull, or } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { writeDb$ } from "../external/db";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import { canonicalChatEventError } from "./canonical-chat-event-read.service";
import { advanceRecurringWorkflowSchedule$ } from "./workflow-automation-run-callback.service";

/**
 * The unique replacement of the queued input is either a recall, a rejection,
 * or a Run claim. A claim needs its own terminal event before it can advance.
 * The poller can repeat this read after any interrupted callback or recall.
 */
export const reconcileRecurringSchedules$ = command(
  async (
    { set },
    queueEventId: string | null,
    signal: AbortSignal,
  ): Promise<void> => {
    const terminal = alias(chatEvents, "schedule_terminal");
    const rows = await set(writeDb$)
      .select({
        automation: workflowAutomationColumns(),
        replacement: chatEvents.eventType,
        rejection: canonicalChatEventError(),
        terminal: terminal.eventType,
        failureReason: terminal.failureReason,
      })
      .from(workflowAutomations)
      .innerJoin(
        chatEvents,
        eq(
          chatEvents.revokesEventId,
          workflowAutomations.pendingScheduleEventId,
        ),
      )
      .leftJoin(
        terminal,
        and(
          eq(terminal.runId, chatEvents.runId),
          chatEventTerminalPredicate(terminal.eventType),
        ),
      )
      .where(
        and(
          eq(workflowAutomations.enabled, true),
          eq(workflowAutomations.kind, "schedule"),
          inArray(workflowAutomations.scheduleType, ["cron", "loop"]),
          isNull(workflowAutomations.officialBlueprintKey),
          isNull(workflowAutomations.nextRunAt),
          queueEventId === null
            ? isNotNull(workflowAutomations.pendingScheduleEventId)
            : eq(workflowAutomations.pendingScheduleEventId, queueEventId),
          or(
            inArray(chatEvents.eventType, ["control.revoke", "input.rejected"]),
            and(
              eq(chatEvents.eventType, "input.prompt"),
              isNotNull(terminal.id),
            ),
          ),
        ),
      )
      .orderBy(workflowAutomations.lastRunAt, workflowAutomations.id)
      .limit(200);
    signal.throwIfAborted();
    for (const row of rows) {
      const skipped =
        row.replacement === "control.revoke" ||
        row.terminal === "run.cancelled" ||
        row.rejection === "insufficient_credits" ||
        row.failureReason === "insufficient_credits";
      await set(
        advanceRecurringWorkflowSchedule$,
        {
          automation: row.automation,
          scheduleEventId: row.automation.pendingScheduleEventId,
          outcome: skipped
            ? "skipped"
            : row.terminal === "run.completed"
              ? "completed"
              : "failed",
        },
        signal,
      );
      signal.throwIfAborted();
    }
  },
);
