import { command } from "ccstate";
import { boolean, int, object } from "zod";
import {
  and,
  asc,
  between,
  count,
  eq,
  exists,
  gt,
  gte,
  inArray,
  notExists,
  sql,
  type SQL,
} from "drizzle-orm";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import {
  chatEventSearchMessages,
  chatEventSearchMessageWatermarks,
} from "@okouai/db/schema/chat-event-search";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatEventSequences } from "@okouai/db/schema/chat-event-sequence";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatSearchIndexText } from "../../lib/chat-search-bigram";
import { parseRawRows } from "../../lib/db-raw-rows";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { optionalEnv } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import {
  projectUserMessage,
  requiredUserMessageForEvent,
} from "./chat-user-message.service";
import {
  canonicalChatEventContent,
  canonicalChatEventUserMessage,
} from "./canonical-chat-event-read.service";
import { visibleChatEventCondition } from "./chat-event-visibility.service";

interface ChatEventSearchProjectionStats {
  readonly threads: number;
  readonly indexedEvents: number;
  readonly deletedDocs: number;
  readonly orphanedThreads: number;
}

interface CandidateThread {
  readonly chatThreadId: string;
  readonly userId: string;
  readonly orgId: string;
}

interface ThreadProjectionStats {
  readonly thread: number;
  readonly indexedEvents: number;
  readonly deletedDocs: number;
}

interface SearchMessageProjection {
  readonly role: SearchableRole;
  readonly text: string;
  readonly textBigram: string;
}

interface ThreadProjectionProgress {
  readonly lagging: boolean;
  readonly rows: readonly ProjectionRow[];
}

interface SearchProjectionBatch {
  readonly messages: CanonicalSearchMessageInsert[];
  readonly revokedEventIds: string[];
}

interface SearchProjectionWriteStats {
  readonly indexedEvents: number;
  readonly deletedDocs: number;
}

type SearchableRole = "user" | "assistant";
interface CanonicalSearchMessageInsert {
  readonly chatThreadId: string;
  readonly seqId: number;
  readonly runId: string | null;
  readonly userId: string;
  readonly orgId: string;
  readonly role: SearchableRole;
  readonly createdAt: Date;
  readonly text: string;
  readonly textBigram: string;
}

const DEFAULT_THREAD_BATCH_SIZE = 500;
const RECENT_EVENT_WINDOW_MS = 5 * 60_000;
const THREAD_EVENT_LIMIT = 1000;

function chatEventSearchThreadBatchSize(): number {
  const raw = optionalEnv("CHAT_EVENT_SEARCH_PROJECTION_BATCH_SIZE");
  if (raw === undefined) {
    return DEFAULT_THREAD_BATCH_SIZE;
  }
  const parsed = Number(raw);
  if (!Number.isInteger(parsed) || parsed <= 0) {
    throw new Error(
      "CHAT_EVENT_SEARCH_PROJECTION_BATCH_SIZE must be a positive integer",
    );
  }
  return parsed;
}

function searchMessageRole(eventType: string): SearchableRole | null {
  if (eventType === "input.prompt" || eventType === "input.rejected") {
    return "user";
  }
  if (eventType === "output.message") {
    return "assistant";
  }
  return null;
}

function searchMessageText(row: {
  readonly eventType: (typeof chatEvents.$inferSelect)["eventType"];
  readonly content: string | null;
  readonly userMessage: UserMessageDocument | null;
}): string | null {
  const userMessage = requiredUserMessageForEvent(
    row.eventType,
    row.userMessage,
  );
  const text = userMessage
    ? projectUserMessage(userMessage).displayText
    : row.content;
  const trimmed = text?.trim() ?? "";
  return trimmed.length > 0 ? trimmed : null;
}

function searchMessageProjection(row: {
  readonly runId: string | null;
  readonly eventType: (typeof chatEvents.$inferSelect)["eventType"];
  readonly content: string | null;
  readonly userMessage: UserMessageDocument | null;
}): SearchMessageProjection | null {
  const role = searchMessageRole(row.eventType);
  if (role === null) {
    return null;
  }
  const text = searchMessageText(row);
  if (text === null) {
    return null;
  }
  return { role, text, textBigram: chatSearchIndexText(text) };
}

type ProjectionRow = Pick<
  typeof chatEvents.$inferSelect,
  "id" | "runId" | "eventType" | "revokesEventId" | "seqId" | "createdAt"
> & {
  content: string | null;
  userMessage: UserMessageDocument | null;
  isVisible: boolean;
};

function nextProjectionWatermark(
  rows: readonly ProjectionRow[],
  lastChatEventSeqId: number,
): number {
  const lastRow = rows[rows.length - 1];
  return rows.length < THREAD_EVENT_LIMIT
    ? Math.max(lastRow?.seqId ?? 0, lastChatEventSeqId)
    : (lastRow?.seqId ?? lastChatEventSeqId);
}

function collectSearchMessageProjections(rows: readonly ProjectionRow[]): {
  readonly projectionByEventId: ReadonlyMap<string, SearchMessageProjection>;
  readonly revokedEventIds: Set<string>;
} {
  const revokedEventIds = new Set<string>();
  const projectionByEventId = new Map<string, SearchMessageProjection>();
  for (const row of rows) {
    if (row.revokesEventId !== null) {
      revokedEventIds.add(row.revokesEventId);
    }
    const projection = searchMessageProjection(row);
    if (projection !== null) {
      projectionByEventId.set(row.id, projection);
    }
  }
  return { projectionByEventId, revokedEventIds };
}

function searchMessage(
  row: ProjectionRow,
  thread: CandidateThread,
  projections: ReadonlyMap<string, SearchMessageProjection>,
  visibleEventIds: ReadonlySet<string>,
): CanonicalSearchMessageInsert | null {
  const projection = projections.get(row.id);
  if (!projection || !visibleEventIds.has(row.id)) {
    return null;
  }
  return {
    chatThreadId: thread.chatThreadId,
    seqId: row.seqId,
    runId: row.runId,
    orgId: thread.orgId,
    userId: thread.userId,
    role: projection.role,
    createdAt: row.createdAt,
    text: projection.text,
    textBigram: projection.textBigram,
  };
}

function emptyThreadProjectionStats(): ThreadProjectionStats {
  return {
    thread: 0,
    indexedEvents: 0,
    deletedDocs: 0,
  };
}

function projectionThreadSelection() {
  return {
    hidden: chatThreads.hidden,
    lastChatEventSeqId:
      sql`COALESCE(${chatEventSequences.lastSeqId}, 0)`.mapWith(
        chatEventSequences.lastSeqId,
      ),
    indexedSeqId:
      sql`COALESCE(${chatEventSearchMessageWatermarks.indexedSeqId}, 0)`.mapWith(
        chatEventSearchMessageWatermarks.indexedSeqId,
      ),
  };
}

function projectionRowSelection() {
  const visibilityPredicate = visibleChatEventCondition();
  return {
    id: chatEvents.id,
    runId: chatEvents.runId,
    eventType: chatEvents.eventType,
    content: canonicalChatEventContent(),
    userMessage: canonicalChatEventUserMessage(),
    revokesEventId: chatEvents.revokesEventId,
    seqId: chatEvents.seqId,
    createdAt: chatEvents.createdAt,
    isVisible: (visibilityPredicate
      ? sql`COALESCE(${visibilityPredicate}, false)`
      : sql`true`
    ).mapWith(zodDriverValueDecoder(boolean())),
  };
}

function projectionRowRangeCondition(
  chatThreadId: string,
  indexedSeqId: number,
) {
  return and(
    eq(chatEvents.chatThreadId, chatThreadId),
    gt(chatEvents.seqId, indexedSeqId),
  );
}

function searchProjectionBatch(
  rows: readonly ProjectionRow[],
  thread: CandidateThread,
  projections: ReadonlyMap<string, SearchMessageProjection>,
  visibleEventIds: ReadonlySet<string>,
  revokedEventIds: ReadonlySet<string>,
): SearchProjectionBatch {
  return {
    messages: rows.flatMap((row) => {
      const message = searchMessage(row, thread, projections, visibleEventIds);
      return message ? [message] : [];
    }),
    revokedEventIds: [...revokedEventIds],
  };
}

function searchProjectionWatermark(
  chatThreadId: string,
  lastChatEventSeqId: number,
  progress: ThreadProjectionProgress,
) {
  return {
    chatThreadId,
    indexedSeqId: nextProjectionWatermark(progress.rows, lastChatEventSeqId),
  };
}

function searchProjectionCommitSql(
  batch: SearchProjectionBatch,
  watermark: ReturnType<typeof searchProjectionWatermark> | null,
) {
  const messages = batch.messages.map((message) => {
    return {
      chat_thread_id: message.chatThreadId,
      seq_id: message.seqId,
      run_id: message.runId,
      user_id: message.userId,
      org_id: message.orgId,
      role: message.role,
      created_at: message.createdAt.toISOString(),
      text: message.text,
      text_bigram: message.textBigram,
    };
  });
  return sql`SELECT indexed_events AS "indexedEvents", deleted_docs AS "deletedDocs"
    FROM public.publish_chat_event_search_projection(
      ${JSON.stringify(messages)}::jsonb,
      ${sql.param(batch.revokedEventIds)}::uuid[],
      ${watermark?.chatThreadId ?? null}::uuid,
      ${watermark?.indexedSeqId ?? null}::bigint
    )`;
}

const searchProjectionWriteSchema = object({
  indexedEvents: int().nonnegative(),
  deletedDocs: int().nonnegative(),
});

function threadProjectionStats(
  progress: ThreadProjectionProgress,
  writes: SearchProjectionWriteStats,
): ThreadProjectionStats {
  return {
    thread: progress.lagging ? 1 : 0,
    indexedEvents: writes.indexedEvents,
    deletedDocs: writes.deletedDocs,
  };
}

const projectThreadWithState$ = command(
  async (
    { set },
    thread: CandidateThread,
    state: {
      readonly hidden: boolean;
      readonly lastChatEventSeqId: number;
      readonly indexedSeqId: number;
    },
    signal: AbortSignal,
  ): Promise<ThreadProjectionStats> => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const chatThreadId = thread.chatThreadId;
    const { lastChatEventSeqId, indexedSeqId } = state;
    const lagging = lastChatEventSeqId > indexedSeqId;
    if (!lagging) {
      return emptyThreadProjectionStats();
    }

    // Search reads only visible threads, and a hidden thread is never made
    // visible again. Publish no documents for it, but still advance the
    // watermark: chat_events retention waits for it.
    const rows: readonly ProjectionRow[] = state.hidden
      ? []
      : await db
          .select(projectionRowSelection())
          .from(chatEvents)
          .where(projectionRowRangeCondition(chatThreadId, indexedSeqId))
          .orderBy(asc(chatEvents.seqId))
          .limit(THREAD_EVENT_LIMIT);
    signal.throwIfAborted();

    const progress: ThreadProjectionProgress = { lagging, rows };
    // Any event type can revoke an earlier one. Resolve every target before
    // chat_events retention can remove its stable thread/sequence coordinate.
    const { projectionByEventId, revokedEventIds } =
      collectSearchMessageProjections(progress.rows);
    const visibleEventIds = new Set<string>();
    for (const row of progress.rows) {
      if (row.isVisible && projectionByEventId.has(row.id)) {
        visibleEventIds.add(row.id);
      }
    }
    const batch = searchProjectionBatch(
      progress.rows,
      thread,
      projectionByEventId,
      visibleEventIds,
      revokedEventIds,
    );
    const query = searchProjectionCommitSql(
      batch,
      searchProjectionWatermark(chatThreadId, lastChatEventSeqId, progress),
    );
    const [writes] = parseRawRows(
      searchProjectionWriteSchema,
      await db.execute(query),
    );
    signal.throwIfAborted();
    if (!writes) {
      throw new Error("Chat search projection returned no write result");
    }
    return threadProjectionStats(progress, writes);
  },
);

const loadProjectionThread$ = command(
  async ({ set }, where: SQL | undefined, signal: AbortSignal) => {
    const [thread] = await set(writeDb$)
      .select({
        chatThreadId: chatThreads.id,
        userId: chatThreads.userId,
        orgId: chatThreads.orgId,
        ...projectionThreadSelection(),
      })
      .from(chatThreads)
      .leftJoin(
        chatEventSequences,
        eq(chatEventSequences.chatThreadId, chatThreads.id),
      )
      .leftJoin(
        chatEventSearchMessageWatermarks,
        eq(chatEventSearchMessageWatermarks.chatThreadId, chatThreads.id),
      )
      .where(where)
      .limit(1);
    signal.throwIfAborted();
    return thread;
  },
);

const projectThread$ = command(
  async (
    { set },
    thread: CandidateThread,
    signal: AbortSignal,
  ): Promise<ThreadProjectionStats> => {
    signal.throwIfAborted();
    const projectionThread = await set(
      loadProjectionThread$,
      eq(chatThreads.id, thread.chatThreadId),
      signal,
    );
    if (!projectionThread) {
      return emptyThreadProjectionStats();
    }
    return await set(projectThreadWithState$, thread, projectionThread, signal);
  },
);

function orphanCleanupRange(startedAt: Date): readonly [string, string] {
  // Each tick covers two of the 16 possible first hex digits. Epoch minutes
  // keep the eight ranges rotating across hour boundaries.
  const minute = Math.floor(startedAt.getTime() / 60_000);
  const first = (minute % 8) * 2;
  return [
    `${first.toString(16)}0000000-0000-0000-0000-000000000000`,
    `${(first + 1).toString(16)}fffffff-ffff-ffff-ffff-ffffffffffff`,
  ];
}

const cleanupOrphanedSearchProjection$ = command(
  async ({ set }, range: readonly [string, string], batchSize: number) => {
    const db = set(writeDb$);
    const threadId = chatEventSearchMessageWatermarks.chatThreadId;
    // Bound both index scans even when there are no orphans to satisfy LIMIT.
    const liveThread = db
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(
        and(eq(chatThreads.id, threadId), between(chatThreads.id, ...range)),
      );
    const orphanedWatermarks = db.$with("orphaned_watermarks").as(
      db
        .select({ chatThreadId: threadId })
        .from(chatEventSearchMessageWatermarks)
        .where(and(between(threadId, ...range), notExists(liveThread)))
        .orderBy(asc(threadId))
        .limit(batchSize),
    );
    const selectedThreadIds = db
      .select({ chatThreadId: orphanedWatermarks.chatThreadId })
      .from(orphanedWatermarks);
    const deletedWatermarks = db.$with("deleted_watermarks").as(
      db
        .delete(chatEventSearchMessageWatermarks)
        .where(
          inArray(
            chatEventSearchMessageWatermarks.chatThreadId,
            selectedThreadIds,
          ),
        )
        .returning({
          chatThreadId: chatEventSearchMessageWatermarks.chatThreadId,
        }),
    );
    const watermarkDeletion = db
      .$with("watermark_deletion")
      .as(
        db
          .select({ orphanedThreads: count().as("orphaned_threads") })
          .from(deletedWatermarks),
      );
    // Consume the complete watermark DELETE before deleting messages. COUNT
    // still produces one row at zero: both deletes use the original selection
    // even when a competing cleaner already deleted its watermarks.
    const deletedMessages = db.$with("deleted_messages").as(
      db.delete(chatEventSearchMessages).where(
        and(
          inArray(chatEventSearchMessages.chatThreadId, selectedThreadIds),
          exists(
            db
              .select({
                orphanedThreads: watermarkDeletion.orphanedThreads,
              })
              .from(watermarkDeletion)
              .where(gte(watermarkDeletion.orphanedThreads, 0)),
          ),
        ),
      ),
    );
    const [stats] = await db
      .with(
        orphanedWatermarks,
        deletedWatermarks,
        watermarkDeletion,
        deletedMessages,
      )
      .select({ orphanedThreads: watermarkDeletion.orphanedThreads })
      .from(watermarkDeletion);
    if (!stats) {
      throw new Error("Orphaned chat search cleanup query returned no row");
    }
    return stats.orphanedThreads;
  },
);

export const projectChatEventSearch$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<ChatEventSearchProjectionStats> => {
    const db = set(writeDb$);
    const startedAt = nowDate();
    const batchSize = chatEventSearchThreadBatchSize();
    const range = orphanCleanupRange(startedAt);
    let orphanedThreads = await set(
      cleanupOrphanedSearchProjection$,
      range,
      batchSize,
    );
    signal.throwIfAborted();
    // Give a busy range one extra batch without starving new messages.
    if (orphanedThreads === batchSize) {
      orphanedThreads += await set(
        cleanupOrphanedSearchProjection$,
        range,
        batchSize,
      );
      signal.throwIfAborted();
    }
    // Overlap minute ticks. At the top of each hour also recover threads
    // that stopped receiving events during an outage or a partial batch.
    const recentThreads = db
      .selectDistinct({ chatThreadId: chatEvents.chatThreadId })
      .from(chatEvents)
      .where(
        gte(
          chatEvents.createdAt,
          new Date(startedAt.getTime() - RECENT_EVENT_WINDOW_MS),
        ),
      );
    const pending = db
      .select({ chatThreadId: chatEventSequences.chatThreadId })
      .from(chatEventSequences)
      .leftJoin(
        chatEventSearchMessageWatermarks,
        eq(
          chatEventSearchMessageWatermarks.chatThreadId,
          chatEventSequences.chatThreadId,
        ),
      )
      .where(
        and(
          startedAt.getUTCMinutes() === 0
            ? undefined
            : inArray(chatEventSequences.chatThreadId, recentThreads),
          gt(
            chatEventSequences.lastSeqId,
            sql`COALESCE(${chatEventSearchMessageWatermarks.indexedSeqId}, 0)`,
          ),
        ),
      )
      .orderBy(asc(chatEventSequences.chatThreadId))
      .limit(batchSize)
      .as("pending");
    const candidateThreads = await db
      .select({
        chatThreadId: chatThreads.id,
        userId: chatThreads.userId,
        orgId: chatThreads.orgId,
      })
      .from(pending)
      .innerJoin(chatThreads, eq(chatThreads.id, pending.chatThreadId))
      .orderBy(asc(chatThreads.id));
    signal.throwIfAborted();

    let threads = 0;
    let indexedEvents = 0;
    let deletedDocs = 0;
    for (const thread of candidateThreads) {
      signal.throwIfAborted();
      const stats = await set(projectThread$, thread, signal);
      signal.throwIfAborted();
      threads += stats.thread;
      indexedEvents += stats.indexedEvents;
      deletedDocs += stats.deletedDocs;
    }
    return {
      threads,
      indexedEvents,
      deletedDocs,
      orphanedThreads,
    };
  },
);
