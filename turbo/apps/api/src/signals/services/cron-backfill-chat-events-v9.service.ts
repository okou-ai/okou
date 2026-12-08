import { command } from "ccstate";
import { eq, isNull, or, sql } from "drizzle-orm";
import { number, object } from "zod";
import { chatEvents } from "@okouai/db/schema/chat-event";

import { parseRawRows } from "../../lib/db-raw-rows";
import { db$, writeDb$ } from "../external/db";

/**
 * Temporary Release 1 background migration worker; delete in Release 2 once
 * `hasRemaining` stays false and Release 1 is inside the rollback floor.
 */
const OWNER_BACKFILL_BATCH_LIMIT = 2000;
const FOLLOWUPS_DELETE_BATCH_LIMIT = 2000;
// Wait past the 5-minute API request drain window before deleting historical
// `output.followups` rows so no outgoing instance can race with cleanup.
const FOLLOWUPS_DRAIN_GRACE_MINUTES = 10;

const countRowSchema = object({
  count: number().int().nonnegative(),
});

export interface ChatEventV9BackfillStats {
  readonly ownerBackfillBatchLimit: number;
  readonly followupsDeleteBatchLimit: number;
  readonly backfilledOwnerRows: number;
  readonly deletedFollowupsRows: number;
  readonly hasRemainingOwnerBackfill: boolean;
  readonly hasRemainingFollowups: boolean;
  readonly hasRemaining: boolean;
  readonly durationMs: number;
}

const deleteHistoricalFollowupsBatch$ = command(
  async ({ set }, signal: AbortSignal): Promise<number> => {
    const db = set(writeDb$);
    const rows = parseRawRows(
      countRowSchema,
      await db.execute(sql`
        WITH batch AS MATERIALIZED (
          SELECT id
          FROM chat_events
          WHERE event_type = 'output.followups'
            AND created_at < (
              timezone('UTC', now())
              - ${FOLLOWUPS_DRAIN_GRACE_MINUTES} * interval '1 minute'
            )::timestamp
          ORDER BY created_at DESC NULLS LAST, id DESC NULLS LAST
          LIMIT ${FOLLOWUPS_DELETE_BATCH_LIMIT}
        ), deleted AS (
          DELETE FROM chat_events AS target
          USING batch
          WHERE target.id = batch.id
            AND target.event_type = 'output.followups'
          RETURNING target.id
        )
        SELECT count(*)::integer AS count FROM deleted
      `),
    );
    signal.throwIfAborted();
    return rows[0]?.count ?? 0;
  },
);

const backfillOwnerBatch$ = command(
  async ({ set }, signal: AbortSignal): Promise<number> => {
    const db = set(writeDb$);
    const rows = parseRawRows(
      countRowSchema,
      await db.execute(sql`
        WITH batch AS MATERIALIZED (
          SELECT id, chat_thread_id
          FROM chat_events
          WHERE user_id IS NULL OR org_id IS NULL
          ORDER BY created_at DESC NULLS LAST, id DESC NULLS LAST
          LIMIT ${OWNER_BACKFILL_BATCH_LIMIT}
        ), updated AS (
          UPDATE chat_events AS target
          SET
            user_id = COALESCE(target.user_id, thread.user_id),
            org_id = COALESCE(target.org_id, thread.org_id)
          FROM batch
          INNER JOIN chat_threads AS thread ON thread.id = batch.chat_thread_id
          WHERE target.id = batch.id
            AND (target.user_id IS NULL OR target.org_id IS NULL)
          RETURNING target.id
        )
        SELECT count(*)::integer AS count FROM updated
      `),
    );
    signal.throwIfAborted();
    return rows[0]?.count ?? 0;
  },
);

const hasRemainingOwnerBackfill$ = command(
  async ({ get }, signal: AbortSignal): Promise<boolean> => {
    const [remaining] = await get(db$)
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(or(isNull(chatEvents.userId), isNull(chatEvents.orgId)))
      .limit(1);
    signal.throwIfAborted();
    return remaining !== undefined;
  },
);

const hasRemainingFollowups$ = command(
  async ({ get }, signal: AbortSignal): Promise<boolean> => {
    const [remaining] = await get(db$)
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(eq(chatEvents.eventType, "output.followups"))
      .limit(1);
    signal.throwIfAborted();
    return remaining !== undefined;
  },
);

export const backfillChatEventsV9$ = command(
  async ({ set }, signal: AbortSignal): Promise<ChatEventV9BackfillStats> => {
    const startedAt = performance.now();
    // Delete historical followups first so owner backfill does not update rows
    // that are about to be removed. Keep every DB statement serial.
    const deletedFollowupsRows = await set(
      deleteHistoricalFollowupsBatch$,
      signal,
    );
    const backfilledOwnerRows = await set(backfillOwnerBatch$, signal);
    const hasRemainingOwnerBackfill = await set(
      hasRemainingOwnerBackfill$,
      signal,
    );
    const hasRemainingFollowups = await set(hasRemainingFollowups$, signal);
    return {
      ownerBackfillBatchLimit: OWNER_BACKFILL_BATCH_LIMIT,
      followupsDeleteBatchLimit: FOLLOWUPS_DELETE_BATCH_LIMIT,
      backfilledOwnerRows,
      deletedFollowupsRows,
      hasRemainingOwnerBackfill,
      hasRemainingFollowups,
      hasRemaining: hasRemainingOwnerBackfill || hasRemainingFollowups,
      durationMs: Math.round(performance.now() - startedAt),
    };
  },
);
