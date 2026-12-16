import { projectSnapshots } from "@okouai/db/schema/project-snapshot";
import { command } from "ccstate";
import { createHash, randomUUID } from "node:crypto";
import { promisify } from "node:util";
import { gunzip, gzip } from "node:zlib";
import { chatThreadSnapshotArchiveSchema } from "@okouai/api-contracts/contracts/chat-threads";
import {
  and,
  asc,
  count,
  eq,
  exists,
  gt,
  gte,
  inArray,
  isNotNull,
  isNull,
  lt,
  lte,
  max,
  min,
  or,
  sql,
} from "drizzle-orm";
import {
  chatThreadEventSequences,
  chatThreadEvents,
} from "@okouai/db/schema/chat-thread-event";
import {
  chatThreadSnapshotGcState,
  chatThreadSnapshots,
} from "@okouai/db/schema/chat-thread-snapshot";
import { userExportEntries } from "@okouai/db/schema/user-export-entry";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { env, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import {
  deleteS3Objects,
  downloadS3Buffer,
  listS3ObjectsPage,
  putImmutableS3Object,
  type S3Object,
} from "../external/s3";
import { isAbortError, settleIncludingAbort } from "../utils";
import { chatThreadSnapshotHeadSelection } from "./chat-thread-event.service";
import {
  chatThreadSnapshotObjectKey,
  isIncrementalChatThreadSnapshot,
} from "./chat-thread-snapshot-object";
import { loadChatThreadSnapshotProjection$ } from "./chat-thread-snapshot-projection.service";

interface SnapshotCompactionStats {
  readonly scopes: number;
  readonly eventsApplied: number;
  readonly eventsPruned: number;
  readonly gc: SnapshotGcStats;
}

interface SnapshotGcStats {
  readonly pagesScanned: number;
  readonly objectsScanned: number;
  readonly deleteAttempts: number;
  readonly objectsDeleted: number;
  readonly deferred: boolean;
  readonly failed: boolean;
}

const log = logger("api:cron:compact-chat-thread-snapshots");
const CHAT_THREAD_EVENT_RETENTION_MS = 7 * 24 * 60 * 60 * 1000;
const DEFAULT_CHAT_THREAD_SNAPSHOT_BATCH_SIZE = 500;
const CHAT_THREAD_SNAPSHOT_EVENT_THRESHOLD = 100;
const DEFAULT_CHAT_THREAD_EVENT_PRUNE_BATCH_SIZE = 500;
const gunzipAsync = promisify(gunzip);
const gzipAsync = promisify(gzip);

function chatThreadSnapshotBatchSize(): number {
  const raw = optionalEnv("CHAT_THREAD_SNAPSHOT_COMPACTION_BATCH_SIZE");
  if (raw === undefined) {
    return DEFAULT_CHAT_THREAD_SNAPSHOT_BATCH_SIZE;
  }
  const parsed = Number(raw);
  if (!Number.isInteger(parsed) || parsed <= 0) {
    throw new Error(
      "CHAT_THREAD_SNAPSHOT_COMPACTION_BATCH_SIZE must be a positive integer",
    );
  }
  return parsed;
}

function chatThreadEventPruneBatchSize(): number {
  const raw = optionalEnv("CHAT_THREAD_EVENT_PRUNE_BATCH_SIZE");
  if (raw === undefined) {
    return DEFAULT_CHAT_THREAD_EVENT_PRUNE_BATCH_SIZE;
  }
  const parsed = Number(raw);
  if (!Number.isInteger(parsed) || parsed <= 0) {
    throw new Error(
      "CHAT_THREAD_EVENT_PRUNE_BATCH_SIZE must be a positive integer",
    );
  }
  return parsed;
}

const SNAPSHOT_GC_GRACE_MS = 7 * 24 * 60 * 60 * 1000;
const SNAPSHOT_GC_SHARDS_PER_RUN = 16;
const SNAPSHOT_GC_PAGE_SIZE = 1000;
const SNAPSHOT_GC_DELETE_QUOTA = 100;
const SNAPSHOT_GC_WORK_BUDGET_MS = 30_000;
const SNAPSHOT_GC_SHARD_COUNT = 256;
const SNAPSHOT_GC_SLOT_MS = 60 * 60 * 1000;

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

interface SnapshotCandidate extends ScopeKey {
  readonly previous: SnapshotHead | null;
  readonly eventCount: number;
  readonly latestEventId: string | null;
  readonly latestSeqId: number | null;
}

function retentionCutoff() {
  return new Date(nowDate().getTime() - CHAT_THREAD_EVENT_RETENTION_MS);
}

/**
 * The allocator can have gaps. Probe only advanced streams and use persisted
 * events for both eligibility and the paired upper cursor. Order eligible
 * scopes by their oldest outstanding work before applying the batch limit.
 */
const findSnapshotCandidates$ = command(
  async ({ get }, limit: number): Promise<readonly SnapshotCandidate[]> => {
    const db = get(db$);
    const streams = chatThreadEventSequences;
    const heads = chatThreadSnapshots;
    const covered = sql`coalesce(${heads.latestEventSeqId}, 0)`;
    const pending = db
      .select({
        total: count().as("total"),
        oldest: min(chatThreadEvents.createdAt).as("oldest"),
        through: max(chatThreadEvents.seqId).as("through_seq"),
      })
      .from(chatThreadEvents)
      .where(
        and(
          eq(chatThreadEvents.userId, streams.userId),
          eq(chatThreadEvents.orgId, streams.orgId),
          gt(chatThreadEvents.seqId, covered),
          lte(chatThreadEvents.seqId, streams.lastSeqId),
        ),
      )
      .as("pending");

    const rows = await db
      .select({
        userId: streams.userId,
        orgId: streams.orgId,
        previous: {
          ...chatThreadSnapshotHeadSelection(),
          // Preserve the exact CAS token, including legacy sub-ms timestamps.
          updatedAt: sql`${heads.updatedAt}::text`.mapWith(pgTextDecoder),
        },
        eventCount: pending.total,
        latestEventId: chatThreadEvents.id,
        latestSeqId: chatThreadEvents.seqId,
      })
      .from(streams)
      .leftJoin(
        heads,
        and(eq(heads.userId, streams.userId), eq(heads.orgId, streams.orgId)),
      )
      .crossJoinLateral(pending)
      .leftJoin(
        chatThreadEvents,
        and(
          eq(chatThreadEvents.userId, streams.userId),
          eq(chatThreadEvents.orgId, streams.orgId),
          eq(chatThreadEvents.seqId, pending.through),
        ),
      )
      .where(
        and(
          or(gt(streams.lastSeqId, covered), isNull(heads.objectKey)),
          or(
            // First build needs a real event. An inline head can have no
            // retained events left, but still needs conversion to an object.
            and(
              isNull(heads.objectKey),
              or(gt(pending.total, 0), isNotNull(heads.userId)),
            ),
            gte(pending.total, CHAT_THREAD_SNAPSHOT_EVENT_THRESHOLD),
            lt(pending.oldest, retentionCutoff()),
          ),
        ),
      )
      .orderBy(asc(pending.oldest), asc(streams.userId), asc(streams.orgId))
      .limit(limit);
    return rows.map((row) => {
      return {
        ...row,
        latestEventId: row.latestEventId ?? row.previous?.latestEventId ?? null,
        latestSeqId: row.latestSeqId ?? row.previous?.latestEventSeqId ?? null,
      };
    });
  },
);

/**
 * Publishes one scope's snapshot head with a single-row compare-and-set on the
 * head the candidate was read from. A lost race is left for the next run.
 */
const publishChatThreadSnapshot$ = command(
  async (
    { set },
    candidate: SnapshotCandidate,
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

const compactCandidate$ = command(
  async (
    { get, set },
    candidate: SnapshotCandidate,
    bucket: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    const previous = candidate.previous;
    let base = null;
    // Never carry forward pre-atomic rows, even when the old digest matches.
    if (
      previous?.objectKey &&
      previous.contentDigest &&
      previous.latestEventSeqId !== null &&
      candidate.latestSeqId !== null &&
      isIncrementalChatThreadSnapshot(
        previous.objectKey,
        candidate.userId,
        candidate.orgId,
      )
    ) {
      const bytes = await get(
        downloadS3Buffer(bucket, previous.objectKey, signal),
      );
      signal.throwIfAborted();
      if (
        createHash("sha256").update(bytes).digest("hex") !==
        previous.contentDigest
      ) {
        throw new Error("Chat thread snapshot digest mismatch");
      }
      const archive = chatThreadSnapshotArchiveSchema.parse(
        JSON.parse((await gunzipAsync(bytes)).toString("utf8")),
      );
      base = {
        threads: archive.chatThreads,
        after: previous.latestEventSeqId,
        through: candidate.latestSeqId,
      };
    }
    signal.throwIfAborted();
    // The projection may already see a later mutation. Its atomic event stays
    // above this fixed cursor and will refresh the same ID on the next pass.
    const chatThreads = await set(
      loadChatThreadSnapshotProjection$,
      candidate,
      base,
    );
    signal.throwIfAborted();
    const compressed = await gzipAsync(
      Buffer.from(JSON.stringify({ chatThreads })),
    );
    signal.throwIfAborted();
    const contentDigest = createHash("sha256").update(compressed).digest("hex");
    const previousKey = base ? (previous?.objectKey ?? null) : null;
    // Only the sequence moved and the projection is byte-identical: keep the
    // existing immutable object and advance the head without another upload.
    const unchanged =
      previousKey !== null &&
      candidate.previous?.contentDigest === contentDigest;
    const objectKey = unchanged
      ? previousKey
      : chatThreadSnapshotObjectKey({
          userId: candidate.userId,
          orgId: candidate.orgId,
        });
    if (!unchanged) {
      await get(
        putImmutableS3Object(
          bucket,
          objectKey,
          compressed,
          "application/json",
          {
            signal,
            contentEncoding: "gzip",
          },
        ),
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

function chatThreadSnapshotGcPrefixes(now: Date): readonly string[] {
  const slot = Math.floor(now.getTime() / SNAPSHOT_GC_SLOT_MS);
  const firstShard =
    (slot * SNAPSHOT_GC_SHARDS_PER_RUN) % SNAPSHOT_GC_SHARD_COUNT;
  // Rotate within the hourly window and on each revisit of that window so
  // dense or failing partitions cannot permanently consume a sibling's quota.
  const startOffset =
    (Math.floor(slot / (SNAPSHOT_GC_SHARD_COUNT / SNAPSHOT_GC_SHARDS_PER_RUN)) +
      Math.floor((now.getTime() % SNAPSHOT_GC_SLOT_MS) / (10 * 60 * 1000))) %
    SNAPSHOT_GC_SHARDS_PER_RUN;
  return Array.from({ length: SNAPSHOT_GC_SHARDS_PER_RUN }, (_, offset) => {
    const shard =
      firstShard + ((startOffset + offset) % SNAPSHOT_GC_SHARDS_PER_RUN);
    return `chat-thread-snapshots/v1/${shard.toString(16).padStart(2, "0")}`;
  });
}

function metadataSnapshotGcPrefixes(now: Date) {
  return chatThreadSnapshotGcPrefixes(now).flatMap((prefix) => {
    const project = prefix.replace(
      "chat-thread-snapshots/v1/",
      "project-snapshots/v1/",
    );
    return Math.floor(now.getTime() / (10 * 60 * 1000)) % 2 === 0
      ? [prefix, project]
      : [project, prefix];
  });
}

const findChatThreadSnapshotGarbage$ = command(
  async (
    { get },
    objects: readonly S3Object[],
    olderThan: Date,
    signal: AbortSignal,
  ): Promise<readonly string[]> => {
    signal.throwIfAborted();
    const keys = objects
      .filter((object) => {
        return object.lastModified < olderThan;
      })
      .map((object) => {
        return object.key;
      });
    if (keys.length === 0) {
      return [];
    }
    const db = get(db$);
    const [snapshotReferences, exportReferences, projectReferences] =
      await Promise.all([
        db
          .select({ objectKey: chatThreadSnapshots.objectKey })
          .from(chatThreadSnapshots)
          .where(inArray(chatThreadSnapshots.objectKey, keys)),
        db
          .selectDistinct({ objectKey: userExportEntries.sourceKey })
          .from(userExportEntries)
          .where(inArray(userExportEntries.sourceKey, keys)),
        db
          .select({ objectKey: projectSnapshots.objectKey })
          .from(projectSnapshots)
          .where(inArray(projectSnapshots.objectKey, keys)),
      ]);
    signal.throwIfAborted();
    const referenced = new Set(
      [...snapshotReferences, ...exportReferences, ...projectReferences].map(
        (row) => {
          return row.objectKey;
        },
      ),
    );
    return keys.filter((key) => {
      return !referenced.has(key);
    });
  },
);

const collectChatThreadSnapshotGarbage$ = command(
  async (
    { get, set },
    bucket: string,
    signal: AbortSignal,
  ): Promise<SnapshotGcStats> => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const now = nowDate();
    const olderThan = new Date(now.getTime() - SNAPSHOT_GC_GRACE_MS);
    const stats = {
      pagesScanned: 0,
      objectsScanned: 0,
      deleteAttempts: 0,
      objectsDeleted: 0,
      deferred: false,
      failed: false,
    };
    const workSignal = AbortSignal.any([
      signal,
      AbortSignal.timeout(SNAPSHOT_GC_WORK_BUDGET_MS),
    ]);
    for (const prefix of metadataSnapshotGcPrefixes(now)) {
      signal.throwIfAborted();
      const remaining = SNAPSHOT_GC_DELETE_QUOTA - stats.deleteAttempts;
      if (remaining === 0 || workSignal.aborted) {
        stats.deferred = true;
        break;
      }
      const pageWork = (async () => {
        workSignal.throwIfAborted();
        await db
          .insert(chatThreadSnapshotGcState)
          .values({ bucket, prefix })
          .onConflictDoNothing();
        workSignal.throwIfAborted();
        const [state] = await db
          .select({
            cursorObjectKey: chatThreadSnapshotGcState.cursorObjectKey,
            cycleId: chatThreadSnapshotGcState.cycleId,
          })
          .from(chatThreadSnapshotGcState)
          .where(
            and(
              eq(chatThreadSnapshotGcState.bucket, bucket),
              eq(chatThreadSnapshotGcState.prefix, prefix),
            ),
          );
        workSignal.throwIfAborted();
        if (!state) {
          throw new Error("Chat thread snapshot GC progress is missing");
        }
        const page = await get(
          listS3ObjectsPage(
            bucket,
            prefix,
            Math.min(SNAPSHOT_GC_PAGE_SIZE, remaining),
            state.cursorObjectKey ?? undefined,
            workSignal,
          ),
        );
        workSignal.throwIfAborted();
        stats.pagesScanned++;
        stats.objectsScanned += page.objects.length;
        const garbage = await set(
          findChatThreadSnapshotGarbage$,
          page.objects,
          olderThan,
          workSignal,
        );
        workSignal.throwIfAborted();
        if (garbage.length > 0) {
          // Failed and uncertain deletes still consume this run's allowance.
          stats.deleteAttempts += garbage.length;
          await get(deleteS3Objects(bucket, garbage, workSignal));
          workSignal.throwIfAborted();
          stats.objectsDeleted += garbage.length;
        }
        const nextCursor = page.isTruncated ? page.objects.at(-1)?.key : null;
        if (nextCursor === undefined) {
          throw new Error(
            "Chat thread snapshot GC page has no resume position",
          );
        }
        // Publish only a fully handled page. The cycle id fences a stale
        // invocation even if a newer scan has already wrapped to the same key.
        const advanced = await db
          .update(chatThreadSnapshotGcState)
          .set({
            cursorObjectKey: nextCursor,
            cycleId: page.isTruncated ? state.cycleId : randomUUID(),
          })
          .where(
            and(
              eq(chatThreadSnapshotGcState.bucket, bucket),
              eq(chatThreadSnapshotGcState.prefix, prefix),
              eq(chatThreadSnapshotGcState.cycleId, state.cycleId),
              state.cursorObjectKey === null
                ? isNull(chatThreadSnapshotGcState.cursorObjectKey)
                : eq(
                    chatThreadSnapshotGcState.cursorObjectKey,
                    state.cursorObjectKey,
                  ),
            ),
          );
        workSignal.throwIfAborted();
        if (!advanced.rowCount || page.isTruncated) {
          stats.deferred = true;
        }
      })();
      const attempt = await settleIncludingAbort(pageWork);
      signal.throwIfAborted();
      if (!attempt.ok) {
        stats.deferred = true;
        const deadlineCancellation =
          workSignal.aborted &&
          (attempt.error === workSignal.reason || isAbortError(attempt.error));
        if (!deadlineCancellation) {
          log.error("Failed chat thread snapshot garbage collection", {
            type: "chat_thread_snapshot_gc_failed",
            prefix,
            error: attempt.error,
          });
          stats.failed = true;
        }
      }
    }
    signal.throwIfAborted();
    return stats;
  },
);

/**
 * Select and delete in one statement. Concurrent pruners cannot turn a
 * selected ID into a delete of a newer, uncovered event reusing that ID.
 */
const pruneCompactedEvents$ = command(
  async ({ set }, limit: number): Promise<number> => {
    const cutoff = retentionCutoff();
    const db = set(writeDb$);
    const expired = db
      .select({ id: chatThreadEvents.id })
      .from(chatThreadEvents)
      .where(
        and(
          lt(chatThreadEvents.createdAt, cutoff),
          // Eligibility must precede LIMIT: an uncovered expired prefix would
          // otherwise be selected on every run and starve later covered events.
          exists(
            db
              .select({ userId: chatThreadSnapshots.userId })
              .from(chatThreadSnapshots)
              .where(
                and(
                  eq(chatThreadSnapshots.userId, chatThreadEvents.userId),
                  eq(chatThreadSnapshots.orgId, chatThreadEvents.orgId),
                  gte(
                    chatThreadSnapshots.latestEventSeqId,
                    chatThreadEvents.seqId,
                  ),
                ),
              ),
          ),
        ),
      )
      .orderBy(asc(chatThreadEvents.createdAt), asc(chatThreadEvents.id))
      .limit(limit);
    const deleted = await db
      .delete(chatThreadEvents)
      .where(inArray(chatThreadEvents.id, expired));
    return deleted.rowCount ?? 0;
  },
);

export const compactChatThreadSnapshots$ = command(
  async ({ set }, signal: AbortSignal): Promise<SnapshotCompactionStats> => {
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const candidates = await set(
      findSnapshotCandidates$,
      chatThreadSnapshotBatchSize(),
    );
    signal.throwIfAborted();
    let scopes = 0;
    let eventsApplied = 0;
    for (const candidate of candidates) {
      if (await set(compactCandidate$, candidate, bucket, signal)) {
        scopes++;
        eventsApplied += candidate.eventCount;
      }
    }
    signal.throwIfAborted();
    const eventsPruned = await set(
      pruneCompactedEvents$,
      chatThreadEventPruneBatchSize(),
    );
    signal.throwIfAborted();
    const gc = await set(collectChatThreadSnapshotGarbage$, bucket, signal);
    signal.throwIfAborted();
    return { scopes, eventsApplied, eventsPruned, gc };
  },
);
