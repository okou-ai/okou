import { workflowScheduleOccurrenceSchema } from "@okouai/api-contracts/contracts/workflows";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { eq, sql } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import {
  nullableDriverValueDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";

/** A legacy fire time alone is not evidence that a Run started. */
export function lastRunPromptTime() {
  return sql`(SELECT ${chatEvents.createdAt} FROM ${chatEvents}
    WHERE ${eq(chatEvents.id, workflowAutomations.lastRunId)}
      AND ${eq(chatEvents.orgId, workflowAutomations.orgId)}
      AND ${eq(chatEvents.userId, workflowAutomations.ownerUserId)}
      AND ${eq(chatEvents.eventType, "input.prompt")})`;
}

/**
 * Old API writers only saved the Run ID. Keep the prompt lookup until those
 * writers have drained and no retained legacy Run can supply a missing start.
 */
export function loopStartedAt() {
  return sql`CASE WHEN ${workflowAutomations.scheduleType} = 'loop'
    THEN COALESCE(${workflowAutomations.lastLoopStartedAt}, ${lastRunPromptTime()})
  END`
    .mapWith(nullableDriverValueDecoder(workflowAutomations.lastLoopStartedAt))
    .as("last_loop_started_at");
}

/**
 * Use the exact scheduled input, its unique consumer and the run's terminal event.
 * A manual run in the same thread cannot change this result. Expired history
 * produces no status, and shared workflow viewers receive no billing details.
 */
export function lastScheduleOccurrence(userId: string) {
  const input = alias(chatEvents, "cron_input");
  const consumer = alias(chatEvents, "cron_consumer");
  const terminal = alias(chatEvents, "cron_terminal");
  const isLoop = eq(workflowAutomations.scheduleType, "loop");
  // Pending ownership covers inputs queued before the old API drains.
  const inputId = sql`CASE WHEN ${isLoop}
    THEN COALESCE(${workflowAutomations.pendingScheduleEventId}, ${workflowAutomations.lastLoopInputId})
    ELSE ${workflowAutomations.lastCronInputId} END`;
  // Nest the subquery so Drizzle preserves its column qualifiers on single-table reads.
  const occurrence = sql`(
      SELECT jsonb_build_object(
        'triggeredAt', to_char(${input.createdAt}, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
        'status', CASE
          WHEN ${consumer.id} IS NULL THEN 'queued'
          WHEN ${consumer.eventType} = 'input.rejected' AND ${consumer.payload}->>'error' = 'insufficient_credits' THEN 'insufficient_credits'
          WHEN ${consumer.eventType} = 'input.rejected' THEN 'rejected'
          WHEN ${consumer.eventType} = 'control.revoke' THEN 'cancelled'
          WHEN ${terminal.eventType} = 'run.completed' THEN 'completed'
          WHEN ${terminal.eventType} = 'run.failed' THEN 'failed'
          WHEN ${terminal.eventType} = 'run.cancelled' THEN 'cancelled'
          WHEN ${consumer.runId} IS NOT NULL THEN 'running'
        END) || CASE WHEN ${isLoop}
          THEN jsonb_build_object('started', ${consumer.runId} IS NOT NULL)
          ELSE '{}'::jsonb END
      FROM ${chatEvents} AS cron_input
      LEFT JOIN ${chatEvents} AS cron_consumer ON ${eq(consumer.revokesEventId, input.id)}
      LEFT JOIN ${chatEvents} AS cron_terminal ON ${eq(terminal.runId, consumer.runId)}
        AND ${chatEventTerminalPredicate(terminal.eventType)}
      WHERE ${eq(input.id, inputId)}
        AND ${eq(input.orgId, workflowAutomations.orgId)}
        AND ${eq(input.userId, workflowAutomations.ownerUserId)}
    )`;
  return sql`CASE
    WHEN ${workflowAutomations.ownerUserId} <> ${userId} THEN NULL
    WHEN ${workflowAutomations.lastCreditSkipAt} IS NOT NULL THEN jsonb_build_object(
      'triggeredAt', to_char(${workflowAutomations.lastCreditSkipAt}, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
      'status', 'insufficient_credits')
    WHEN ${inputId} IS NOT NULL THEN ${occurrence} END`.mapWith(
    nullableDriverValueDecoder(
      zodDriverValueDecoder(workflowScheduleOccurrenceSchema),
    ),
  );
}
