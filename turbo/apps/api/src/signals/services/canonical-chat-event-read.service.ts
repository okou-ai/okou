import { readStoredMessageParts } from "@okouai/api-contracts/contracts/stored-message-parts";
import {
  userMessageDocumentSchema,
  userMessageModelPartSchema,
} from "@okouai/api-contracts/validators/chat-threads";
import { chatInputModelSelectionSchema } from "@okouai/api-contracts/contracts/chat-input-model";
import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { formatChatRunFailure } from "@okouai/api-contracts/contracts/errors";
import { knownRunFailureReasonSchema } from "@okouai/api-contracts/contracts/run-failure-reasons";
import { projectRunFailureRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { sql, type SQLWrapper } from "drizzle-orm";
import { array, preprocess, uuid } from "zod";

import {
  nullableDriverValueDecoder,
  pgTextDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";

const chatEventUserMessageDecoder = zodDriverValueDecoder(
  preprocess(readStoredMessageParts, userMessageDocumentSchema),
);
const chatEventRunModelDecoder = zodDriverValueDecoder(
  userMessageModelPartSchema,
);
const requiredOfficialWorkflowIdsDecoder = zodDriverValueDecoder(
  array(uuid())
    .min(1)
    .refine((workflowIds) => {
      return new Set(workflowIds).size === workflowIds.length;
    }, "Official Workflow source IDs must be unique"),
);

/** Canonical payload leaves projected from chat_events.payload. */
export function canonicalChatEventContent() {
  return canonicalChatEventText(sql`${chatEvents.payload}->>'content'`);
}

export function canonicalChatEventUserMessage(
  payload: SQLWrapper = chatEvents.payload,
) {
  return sql`${payload}->'userMessage'`.mapWith(
    nullableDriverValueDecoder(chatEventUserMessageDecoder),
  );
}

/** Read the model annotation persisted on a claimed Run input event. */
export function canonicalChatEventRunModel(
  payload: SQLWrapper = chatEvents.payload,
) {
  return sql`jsonb_path_query_first(${payload}, '$.userMessage.parts[*] ? (@.type == "model")')`.mapWith(
    nullableDriverValueDecoder(chatEventRunModelDecoder),
  );
}

/** Validate the strict server-owned authority read from its private column. */
export function parseCanonicalChatEventRequiredOfficialWorkflowIds(
  workflowIds: readonly string[] | null,
): readonly string[] | null {
  return workflowIds === null
    ? null
    : requiredOfficialWorkflowIdsDecoder.mapFromDriverValue(workflowIds);
}

export function canonicalChatEventError() {
  return sql`CASE WHEN ${chatEvents.eventType} IN ('run.failed', 'run.cancelled')
    THEN NULL ELSE ${chatEvents.payload}->>'error' END`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );
}

function canonicalChatEventText(ordinaryText: SQLWrapper) {
  const reasons = knownRunFailureReasonSchema.options.map((failureReason) => {
    return sql`WHEN ${failureReason} THEN ${formatChatRunFailure(failureReason)}`;
  });
  return sql`CASE
    WHEN ${chatEvents.eventType} = 'run.failed' THEN
      CASE ${chatEvents.failureReason} ${sql.join(reasons, sql` `)}
        ELSE ${formatChatRunFailure(undefined)} END
    WHEN ${chatEvents.eventType} = 'run.cancelled' THEN 'Run cancelled'
    ELSE ${ordinaryText} END`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );
}

/**
 * Text an external channel delivers for an event. A terminal Run row carries
 * the external-surface copy its failure callback committed from the Run's
 * model facts, so delivery needs no second Run read.
 */
export function canonicalChatEventDeliveryContent() {
  return sql`${chatEvents.payload}->>'content'`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );
}

/** Identify terminal Run rows for delivery-time recovery and credit guidance. */
export function canonicalChatEventRunFailureId() {
  return sql`CASE WHEN ${chatEvents.eventType} IN ('run.failed', 'run.cancelled')
    THEN ${chatEvents.runId} ELSE NULL END`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );
}

/** Canonical payload leaves projected from a decoded event row. */
export function canonicalChatEventRowContent(row: ChatEventRow): string | null {
  return projectRunFailureRow(row).payload?.content ?? null;
}

export function canonicalChatEventRowUserMessage(row: ChatEventRow) {
  const userMessage = row.payload?.userMessage;
  return userMessage === undefined
    ? null
    : chatEventUserMessageDecoder.mapFromDriverValue(userMessage);
}

export function canonicalChatEventRowError(row: ChatEventRow): string | null {
  if (row.eventType === "run.failed" || row.eventType === "run.cancelled") {
    return null;
  }
  return row.payload?.error ?? null;
}

/** Strictly validate a non-NULL private immutable model decision. */
export function canonicalChatInputModelSelection(
  source: SQLWrapper = chatEvents.modelSelection,
) {
  return sql`${source}`.mapWith(
    nullableDriverValueDecoder(
      zodDriverValueDecoder(chatInputModelSelectionSchema),
    ),
  );
}
