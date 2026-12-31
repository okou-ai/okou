import { artifactSnapshots } from "@okouai/db/schema/artifact-event";
import { projectSnapshots } from "@okouai/db/schema/project-snapshot";
import { command } from "ccstate";
import { createHash, randomUUID } from "node:crypto";
import { promisify } from "node:util";
import { gunzip } from "node:zlib";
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
  downloadS3Buffer$,
  listS3ObjectsPage,
  type S3Object,
} from "../external/s3";
import { isAbortError, settleIncludingAbort } from "../utils";
import { createChatThreadReplay } from "@okouai/core/chat-thread-event-replay";
import {
  chatThreadReplayPage$,
  chatThreadSnapshotHeadSelection,
} from "./chat-thread-event.service";
import { isIncrementalChatThreadSnapshot } from "./chat-thread-snapshot-object";
import {
  storeChatThreadSnapshot$,
  type SnapshotPublication,
} from "./chat-thread-snapshot-publication.service";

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

interface SnapshotCandidate extends SnapshotPublication {
  readonly eventCount: number;
  readonly latestEventId: string;
  readonly latestSeqId: number;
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
      .innerJoin(
        chatThreadEvents,
        and(
          eq(chatThreadEvents.userId, streams.userId),
          eq(chatThreadEvents.orgId, streams.orgId),
          eq(chatThreadEvents.seqId, pending.through),
        ),
      )
      .where(
        and(
          gt(streams.lastSeqId, covered),
          or(
            isNull(heads.userId),
            gte(pending.total, CHAT_THREAD_SNAPSHOT_EVENT_THRESHOLD),
            lt(pending.oldest, retentionCutoff()),
          ),
        ),
      )
      .orderBy(asc(pending.oldest), asc(streams.userId), asc(streams.orgId))
      .limit(limit);
    return rows;
  },
);

const compactCandidate$ = command(
  async (
    { set },
    candidate: SnapshotCandidate,
    bucket: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    const previous = candidate.previous;
    let replay;
    if (previous === null) {
      replay = createChatThreadReplay([]);
    } else {
      if (
        !previous.objectKey ||
        !previous.contentDigest ||
        !isIncrementalChatThreadSnapshot(
          previous.objectKey,
          candidate.userId,
          candidate.orgId,
        )
      ) {
        throw new Error("Chat thread snapshot requires an offline baseline");
      }
      const bytes = await set(
        downloadS3Buffer$,
        { bucket, key: previous.objectKey },
        signal,
      );
      signal.throwIfAborted();
      if (
        createHash("sha256").update(bytes).digest("hex") !==
        previous.contentDigest
      ) {
        throw new Error("Chat thread snapshot digest mismatch");
      }
      const uncompressed = await gunzipAsync(bytes);
      signal.throwIfAborted();
      const archive = chatThreadSnapshotArchiveSchema.parse(
        JSON.parse(uncompressed.toString("utf8")),
      );
      replay = createChatThreadReplay(archive.chatThreads);
    }

    // The selected range can contain allocation gaps. Check the actual row
    // count and terminal event before publishing or pruning anything.
    let after = previous?.latestEventSeqId ?? 0;
    let count = 0;
    let lastId: string | undefined;
    while (after < candidate.latestSeqId) {
      signal.throwIfAborted();
      const events = await set(
        chatThreadReplayPage$,
        {
          userId: candidate.userId,
          orgId: candidate.orgId,
          after,
          through: candidate.latestSeqId,
        },
        signal,
      );
      signal.throwIfAborted();
      const last = events.at(-1);
      if (!last) {
        break;
      }
      for (const event of events) {
        replay.apply(event);
      }
      count += events.length;
      after = last.seqId;
      lastId = last.id;
    }
    if (
      count !== candidate.eventCount ||
      lastId !== candidate.latestEventId ||
      after !== candidate.latestSeqId
    ) {
      // A concurrent publisher may already have pruned part of this range.
      return false;
    }
    return await set(
      storeChatThreadSnapshot$,
      candidate,
      replay.finish(),
      previous?.contentDigest ?? null,
      signal,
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
    const artifact = prefix.replace(
      "chat-thread-snapshots/v1/",
      "artifact-snapshots/v1/",
    );
    const groups = [prefix, project, artifact];
    const offset = Math.floor(now.getTime() / (10 * 60 * 1000)) % groups.length;
    return [...groups.slice(offset), ...groups.slice(0, offset)];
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
          .where(inArray(projectSnapshots.objectKey, keys))
          .unionAll(
            db
              .select({ objectKey: artifactSnapshots.objectKey })
              .from(artifactSnapshots)
              .where(inArray(artifactSnapshots.objectKey, keys)),
          ),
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
