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

/**
 * Use the exact cron input, its unique consumer and the run's terminal event.
 * A manual run in the same thread cannot change this result. Expired history
 * produces no status, and shared workflow viewers receive no billing details.
 */
export function lastScheduleOccurrence(userId: string) {
  const input = alias(chatEvents, "cron_input");
  const consumer = alias(chatEvents, "cron_consumer");
  const terminal = alias(chatEvents, "cron_terminal");
  return sql`CASE
    WHEN ${workflowAutomations.ownerUserId} <> ${userId} THEN NULL
    WHEN ${workflowAutomations.lastCreditSkipAt} IS NOT NULL THEN jsonb_build_object(
      'triggeredAt', to_char(${workflowAutomations.lastCreditSkipAt}, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
      'status', 'insufficient_credits')
    WHEN ${workflowAutomations.lastCronInputId} IS NOT NULL THEN (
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
        END)
      FROM ${chatEvents} AS cron_input
      LEFT JOIN ${chatEvents} AS cron_consumer ON ${eq(consumer.revokesEventId, input.id)}
      LEFT JOIN ${chatEvents} AS cron_terminal ON ${eq(terminal.runId, consumer.runId)}
        AND ${chatEventTerminalPredicate(terminal.eventType)}
      WHERE ${eq(input.id, workflowAutomations.lastCronInputId)}
        AND ${eq(input.orgId, workflowAutomations.orgId)}
        AND ${eq(input.userId, workflowAutomations.ownerUserId)}
    ) END`.mapWith(
    nullableDriverValueDecoder(
      zodDriverValueDecoder(workflowScheduleOccurrenceSchema),
    ),
  );
}
