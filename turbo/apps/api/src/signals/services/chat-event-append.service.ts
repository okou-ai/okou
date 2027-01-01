import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatRelations } from "@okouai/db/schema/chat-relation";
import { sql, type SQL } from "drizzle-orm";
import { number, object, uuid } from "zod";
import {
  pgInt8ToSafeIntegerSchema,
  pgTimestampWithoutTimezoneToDateSchema,
} from "../../lib/db-raw-rows";

type ChatEventAppendConflict = "none" | "any" | "id" | "run-lifecycle";
export interface ChatEventRelationSource {
  readonly orgId: string;
  readonly userId: string;
  readonly threadId: string;
  readonly runId: string;
  readonly createsThread: boolean;
}
export type PreparedChatEventRow = Omit<
  typeof chatEvents.$inferInsert,
  "seqId" | "contextType" | "id" | "createdAt" | "userId" | "orgId"
> & {
  readonly id: string;
  readonly createdAt: Date;
  readonly userId?: string | null;
  readonly orgId?: string | null;
  readonly contextType?: string | null;
};

export const chatEventAppendResultSchema = object({
  id: uuid(),
  createdAt: pgTimestampWithoutTimezoneToDateSchema,
  seqId: pgInt8ToSafeIntegerSchema,
  sequenceNumber: number().int().nullable(),
});

/** Preserve the single-event command result without leaking batch-only fields. */
export const chatEventCommandResultSchema =
  chatEventAppendResultSchema.transform(({ id, createdAt, seqId }) => {
    return { id, createdAt, seqId };
  });

function conflictClause(conflict: ChatEventAppendConflict): SQL {
  if (conflict === "any") {
    return sql`ON CONFLICT DO NOTHING`;
  }
  if (conflict === "id") {
    return sql`ON CONFLICT (id) DO NOTHING`;
  }
  if (conflict === "run-lifecycle") {
    return sql`ON CONFLICT (run_id) WHERE event_type IN ('run.completed', 'run.failed', 'run.cancelled') DO NOTHING`;
  }
  return sql.empty();
}

/** A single event whose destination is selected by the owning statement. */
interface SelectedThreadEvent {
  readonly event: Omit<PreparedChatEventRow, "chatThreadId">;
  readonly thread: SQL;
}

/**
 * One SQL statement owns allocation and insertion, including cross-thread batches.
 * Sorted reservations establish a common lock order. Intentional conflicts consume
 * positions; a SQL error rolls allocation back together with the insert.
 * An optional input predicate runs before counts or reservations are produced.
 */
export function canonicalChatEventInputQueries(
  values: readonly PreparedChatEventRow[] | SelectedThreadEvent,
  inputEligibility?: SQL,
) {
  const rows = "event" in values ? [values.event] : values;
  const serialized = JSON.stringify(
    rows.map((value, ordinal) => {
      return {
        ...value,
        ordinal,
        createdAt: value.createdAt.toISOString(),
      };
    }),
  );
  // Resolve the single event's destination before reserving a sequence.
  // An empty thread selection produces no input.
  const input =
    "event" in values
      ? sql`(SELECT jsonb_set(${serialized}::jsonb, '{0,chatThreadId}', to_jsonb(thread.id))
        FROM (${values.thread}) AS thread(id))`
      : serialized;
  return {
    input: sql`SELECT * FROM jsonb_to_recordset(${input}::jsonb) AS event(
        id uuid, "chatThreadId" uuid, "userId" text, "orgId" text, "autonomyBudget" integer, "sourceNodeAccess" boolean,
        "firebaseTestLab" boolean, "runId" uuid, "revokesEventId" uuid,
        "eventType" text, payload jsonb, "modelSelection" jsonb, "failureReason" text,
        "requiredOfficialWorkflowIds" uuid[], "contextType" text, "contextId" uuid,
        "runEventSequenceNumber" integer, "runEventId" text,
        "createdAt" timestamp, ordinal integer
      )${inputEligibility ? sql` WHERE ${inputEligibility}` : sql.empty()}
    `,
    counts: sql`SELECT "chatThreadId" AS chat_thread_id, count(*) AS event_count
      FROM input GROUP BY "chatThreadId"
    `,
    reserved: sql`INSERT INTO chat_event_sequences (chat_thread_id, last_seq_id)
      SELECT counts.chat_thread_id, counts.event_count
      FROM counts
      ORDER BY counts.chat_thread_id
      ON CONFLICT (chat_thread_id) DO UPDATE
        SET last_seq_id = chat_event_sequences.last_seq_id + EXCLUDED.last_seq_id
      RETURNING chat_thread_id, last_seq_id`,
  };
}

export function canonicalChatEventInputCtes(
  values: readonly PreparedChatEventRow[],
  inputEligibility?: SQL,
): SQL {
  const queries = canonicalChatEventInputQueries(values, inputEligibility);
  return sql`input AS MATERIALIZED (${queries.input}),
    counts AS MATERIALIZED (${queries.counts}),
    reserved AS (${queries.reserved})`;
}

/** Pure INSERT for rows prepared and reserved by canonicalChatEventInputCtes. */
export function canonicalChatEventInsertSql(
  conflict: ChatEventAppendConflict,
  source?: {
    readonly eligibility?: SQL;
    readonly sequenceOffset?: SQL;
    readonly threadIdentity?: SQL;
  },
): SQL {
  const sequenceOffset =
    source?.sequenceOffset ??
    sql`row_number() OVER (
    PARTITION BY input."chatThreadId" ORDER BY input.ordinal
  )`;
  const threadIdentity = source?.threadIdentity ?? sql`input."chatThreadId"`;
  return sql`
      INSERT INTO chat_events (
        id, chat_thread_id, user_id, org_id, autonomy_budget, source_node_access,
        firebase_test_lab, run_id, revokes_event_id, event_type, payload, model_selection,
        failure_reason, required_official_workflow_ids, context_type, context_id,
        run_event_sequence_number, run_event_id, seq_id, created_at
      )
      SELECT input.id, ${threadIdentity},
        COALESCE(input."userId", thread_owner.user_id),
        COALESCE(input."orgId", thread_owner.org_id),
        input."autonomyBudget", input."sourceNodeAccess",
        input."firebaseTestLab", input."runId", input."revokesEventId",
        input."eventType", input.payload, input."modelSelection", input."failureReason",
        input."requiredOfficialWorkflowIds", input."contextType", input."contextId",
        input."runEventSequenceNumber", input."runEventId",
        reserved.last_seq_id - counts.event_count + ${sequenceOffset}, input."createdAt"
      FROM input
      JOIN counts ON counts.chat_thread_id = input."chatThreadId"
      LEFT JOIN reserved ON reserved.chat_thread_id = input."chatThreadId"
      LEFT JOIN chat_threads AS thread_owner
        ON thread_owner.id = input."chatThreadId"
        AND (input."userId" IS NULL OR input."orgId" IS NULL)
      ${source?.eligibility ? sql`WHERE ${source.eligibility}` : sql.empty()}
      ORDER BY input.ordinal
      ${conflictClause(conflict)}
      RETURNING id, created_at, seq_id, run_event_sequence_number`;
}

/** Atomic default append; compound owners reuse its same reservation/INSERT. */
export function canonicalChatEventAppendCtes(
  values: readonly PreparedChatEventRow[],
  conflict: ChatEventAppendConflict,
  inputEligibility?: SQL,
): SQL {
  // Attribute only winning input replacements, both at admission and active delivery.
  const consumesInput = values.some((value) => {
    return (
      value.eventType === "input.prompt" &&
      typeof value.runId === "string" &&
      typeof value.revokesEventId === "string"
    );
  });
  const relationAttribution = consumesInput
    ? sql`, attributed_relations AS (
    UPDATE chat_relations AS relation SET target_run_id = input."runId"
    FROM input JOIN inserted ON inserted.id = input.id
    WHERE relation.message_event_id = input."revokesEventId"
      AND relation.target_chat_thread_id = input."chatThreadId"
      AND relation.type = 'message' AND relation.target_run_id IS NULL
      AND input."eventType" = 'input.prompt' AND input."runId" IS NOT NULL
  )`
    : sql.empty();
  return sql`
    ${canonicalChatEventInputCtes(values, inputEligibility)},
    inserted AS (${canonicalChatEventInsertSql(conflict)})
    ${relationAttribution}
  `;
}

/** Record cross-thread message/creation relations for inserted canonical events. */
export function chatEventRelationInsertCte(
  source: ChatEventRelationSource,
  returning?: SQL,
): SQL {
  return sql`normal_send_relations AS (
      INSERT INTO ${chatRelations} (
        org_id, user_id, type, source_chat_thread_id, target_chat_thread_id,
        source_run_id, message_event_id, created_at
      )
      SELECT ${source.orgId}, ${source.userId}, action.type,
        ${source.threadId}, input."chatThreadId", ${source.runId},
        CASE WHEN action.type = 'message' THEN inserted.id ELSE NULL END,
        inserted.created_at
      FROM input JOIN inserted ON inserted.id = input.id
      CROSS JOIN (VALUES ('message'), ('created')) AS action(type)
      WHERE input."chatThreadId" <> ${source.threadId}::uuid
        AND (action.type = 'message' OR ${source.createsThread})
      ${returning ? sql`RETURNING ${returning}` : sql.empty()}
    )`;
}

/** Standalone append; compound writers reuse the same allocation and insertion. */
export function appendCanonicalChatEventsSql(
  values: readonly PreparedChatEventRow[],
  conflict: ChatEventAppendConflict,
  inputEligibility?: SQL,
): SQL {
  return sql`
    WITH ${canonicalChatEventAppendCtes(values, conflict, inputEligibility)}
    SELECT inserted.id, inserted.created_at::text AS "createdAt",
      inserted.seq_id AS "seqId", inserted.run_event_sequence_number AS "sequenceNumber"
    FROM inserted
  `;
}
