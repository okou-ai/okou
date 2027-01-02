import { chatActionRequests } from "@okouai/db/schema/chat-action-request";
import { command } from "ccstate";
import { and, asc, inArray, lt } from "drizzle-orm";
import { now } from "../../lib/time";
import { writeDb$ } from "../external/db";

const RETENTION_MS = 3 * 24 * 60 * 60 * 1000;
const CLEANUP_BATCH_SIZE = 1000;
const MAX_BATCHES = 10;

export const cleanupChatActions$ = command(
  async ({ set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    const currentMs = now();
    const cutoff = new Date(currentMs - RETENTION_MS);
    const current = new Date(currentMs);
    let deleted = 0;

    for (let batch = 0; batch < MAX_BATCHES; batch += 1) {
      signal.throwIfAborted();
      const candidates = await db
        .select({ id: chatActionRequests.id })
        .from(chatActionRequests)
        .where(
          and(
            lt(chatActionRequests.createdAt, cutoff),
            lt(chatActionRequests.expiresAt, current),
          ),
        )
        .orderBy(asc(chatActionRequests.createdAt), asc(chatActionRequests.id))
        .limit(CLEANUP_BATCH_SIZE);
      signal.throwIfAborted();
      if (!candidates.length) {
        break;
      }
      const removed = await db
        .delete(chatActionRequests)
        .where(
          and(
            inArray(
              chatActionRequests.id,
              candidates.map((row) => {
                return row.id;
              }),
            ),
            lt(chatActionRequests.createdAt, cutoff),
            lt(chatActionRequests.expiresAt, current),
          ),
        );
      signal.throwIfAborted();
      deleted += removed.rowCount ?? 0;
      if (candidates.length < CLEANUP_BATCH_SIZE) {
        break;
      }
    }

    return { deleted };
  },
);
