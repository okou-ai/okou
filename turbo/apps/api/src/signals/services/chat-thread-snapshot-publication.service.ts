import { command } from "ccstate";
import { createHash } from "node:crypto";
import { promisify } from "node:util";
import { gzip } from "node:zlib";
import { and, eq, sql } from "drizzle-orm";
import { chatThreadSnapshotArchiveSchema } from "@okouai/api-contracts/contracts/chat-threads";
import type { EventDrivenChatThread } from "@okouai/core/chat-thread-event-replay";
import { chatThreadSnapshots } from "@okouai/db/schema/chat-thread-snapshot";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { putImmutableS3Object$ } from "../external/s3";
import { chatThreadSnapshotObjectKey } from "./chat-thread-snapshot-object";

const gzipAsync = promisify(gzip);

interface ScopeKey {
  readonly userId: string;
  readonly orgId: string;
}

interface SnapshotHead {
  readonly latestEventId: string | null;
  readonly latestEventSeqId: number | null;
  readonly objectKey: string | null;
  readonly contentDigest: string | null;
  readonly updatedAt: string;
}

export interface SnapshotPublication extends ScopeKey {
  readonly previous: SnapshotHead | null;
  readonly latestEventId: string | null;
  readonly latestSeqId: number | null;
}

/**
 * Publishes one scope's snapshot head with a single-row compare-and-set on the
 * head the candidate was read from. A lost race is left for the next run.
 */
const publishChatThreadSnapshot$ = command(
  async (
    { set },
    candidate: SnapshotPublication,
    objectKey: string,
    contentDigest: string,
  ): Promise<boolean> => {
    const updatedAt = nowDate();
    const db = set(writeDb$);
    if (candidate.previous === null) {
      const inserted = await db
        .insert(chatThreadSnapshots)
        .values({
          userId: candidate.userId,
          orgId: candidate.orgId,
          latestEventId: candidate.latestEventId,
          latestEventSeqId: candidate.latestSeqId,
          objectKey,
          contentDigest,
          createdAt: updatedAt,
          updatedAt,
        })
        .onConflictDoNothing();
      return (inserted.rowCount ?? 0) > 0;
    }
    const previous = candidate.previous;
    const updated = await db
      .update(chatThreadSnapshots)
      .set({
        latestEventId: candidate.latestEventId,
        latestEventSeqId: candidate.latestSeqId,
        objectKey,
        contentDigest,
        updatedAt,
      })
      .where(
        and(
          eq(chatThreadSnapshots.userId, candidate.userId),
          eq(chatThreadSnapshots.orgId, candidate.orgId),
          eq(
            chatThreadSnapshots.updatedAt,
            sql`${previous.updatedAt}::timestamp`,
          ),
          sql`${chatThreadSnapshots.objectKey} IS NOT DISTINCT FROM ${previous.objectKey}`,
          sql`${chatThreadSnapshots.latestEventSeqId} IS NOT DISTINCT FROM ${previous.latestEventSeqId}`,
        ),
      );
    return (updated.rowCount ?? 0) > 0;
  },
);

export const storeChatThreadSnapshot$ = command(
  async (
    { set },
    candidate: SnapshotPublication,
    threads: readonly EventDrivenChatThread[],
    verifiedDigest: string | null,
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    // Restore mobile wire defaults and serialize in stable schema order.
    const archive = chatThreadSnapshotArchiveSchema.parse({
      chatThreads: threads.map((thread) => {
        return {
          ...thread,
          hasDraft: thread.hasDraft ? true : undefined,
          cloudBrowserEnabled: true,
        };
      }),
    });
    const compressed = await gzipAsync(Buffer.from(JSON.stringify(archive)));
    signal.throwIfAborted();
    const contentDigest = createHash("sha256").update(compressed).digest("hex");
    const previous = candidate.previous;
    // Only reuse an object whose bytes the caller has verified. Repairs always
    // publish a fresh object, even if a missing object's digest still matches.
    const unchanged = previous?.objectKey && verifiedDigest === contentDigest;
    const objectKey = unchanged
      ? previous.objectKey
      : chatThreadSnapshotObjectKey(candidate);
    if (!unchanged) {
      await set(
        putImmutableS3Object$,
        {
          bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
          key: objectKey,
          body: compressed,
          contentType: "application/json",
          contentEncoding: "gzip",
        },
        signal,
      );
      signal.throwIfAborted();
    }
    return await set(
      publishChatThreadSnapshot$,
      candidate,
      objectKey,
      contentDigest,
    );
  },
);
