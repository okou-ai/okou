import {
  chatEventRowSchema,
  type ChatEventRow,
} from "@okouai/api-contracts/contracts/chat-event-rows";
import { projectRunFailureRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import {
  CURRENT_CHAT_EVENT_SCHEMA_VERSION,
  type ChatEventCursor,
} from "@okouai/api-contracts/contracts/chat-event-schema-version";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatThreadOrganizationPredicate } from "./chat-thread-organization.service";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatEventSearchMessageWatermarks } from "@okouai/db/schema/chat-event-search";
import { chatEventSnapshots } from "@okouai/db/schema/chat-event-snapshot";
import { command, computed, type Computed } from "ccstate";
import {
  and,
  asc,
  desc,
  eq,
  gt,
  gte,
  isNotNull,
  lte,
  not,
  sql,
} from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { db$ } from "../external/db";
import { canonicalChatEventContent } from "./canonical-chat-event-read.service";
import { chatEventTypeIn } from "./chat-event-type.service";

/** Text of the newest non-blank output message the Runner reported delivering
 * (sequence <= `lastEventSequence`). A Run with none has no reply. */
export const loadCompletedRunOutput$ = command(
  async (
    { get },
    args: {
      readonly runId: string;
      readonly lastEventSequence: number | null;
    },
  ): Promise<string | null> => {
    if (args.lastEventSequence === null) {
      return null;
    }

    const [event] = await get(db$)
      .select({ content: canonicalChatEventContent() })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.runId, args.runId),
          chatEventTypeIn(["output.message"]),
          isNotNull(chatEvents.runEventSequenceNumber),
          isNotNull(canonicalChatEventContent()),
          not(sql`${canonicalChatEventContent()} ~ '^[[:space:]]*$'`),
          lte(chatEvents.runEventSequenceNumber, args.lastEventSequence),
        ),
      )
      .orderBy(desc(chatEvents.runEventSequenceNumber))
      .limit(1);
    return event?.content ?? null;
  },
);

const THREAD_START_SEQ_ID = 0;
const CHAT_EVENT_RETENTION_DAYS = 30;

export const snapshotCandidateHead = alias(
  chatEventSnapshots,
  "current_chat_event_snapshot",
);

export function snapshotCandidateSelection() {
  return {
    chatThreadId: chatThreads.id,
    indexedSeqId: chatEventSearchMessageWatermarks.indexedSeqId,
    lastMessageAt: chatThreads.lastMessageAt,
    headId: snapshotCandidateHead.id,
    headLastSeqId: snapshotCandidateHead.lastSeqId,
    headLastEventId: snapshotCandidateHead.lastEventId,
    headTerminalSeqId: snapshotCandidateHead.terminalSeqId,
    headTerminalEventId: snapshotCandidateHead.terminalEventId,
    headObjectKey: snapshotCandidateHead.objectKey,
    headArchiveSchemaVersion: snapshotCandidateHead.archiveSchemaVersion,
  };
}

export function chatEventRowSelection() {
  return {
    id: chatEvents.id,
    chatThreadId: chatEvents.chatThreadId,
    runId: chatEvents.runId,
    revokesEventId: chatEvents.revokesEventId,
    eventType: chatEvents.eventType,
    payload: chatEvents.payload,
    failureReason: chatEvents.failureReason,
    contextType: chatEvents.contextType,
    contextId: chatEvents.contextId,
    runEventSequenceNumber: chatEvents.runEventSequenceNumber,
    runEventId: chatEvents.runEventId,
    seqId: chatEvents.seqId,
    createdAt: chatEvents.createdAt,
  };
}

export function chatEventRetentionCutoff() {
  return sql`(timezone('UTC', now()) - ${CHAT_EVENT_RETENTION_DAYS} * interval '1 day')::timestamp`;
}

export function retentionEventRowSelection() {
  return {
    id: chatEvents.id,
    chatThreadId: chatEvents.chatThreadId,
    runId: chatEvents.runId,
    eventType: chatEvents.eventType,
    seqId: chatEvents.seqId,
    // Text keeps microseconds so the cursor compares at full precision.
    createdAt: sql`${chatEvents.createdAt}::text`.mapWith(pgTextDecoder),
  };
}

export function snapshotArchivePageReadPlan(args: {
  readonly threadId: string;
  readonly afterSeqId: number;
  readonly throughSeqId: number;
  readonly limit: number;
}) {
  return {
    columns: chatEventRowSelection(),
    condition: and(
      eq(chatEvents.chatThreadId, args.threadId),
      gt(chatEvents.seqId, args.afterSeqId),
      lte(chatEvents.seqId, args.throughSeqId),
    ),
    order: asc(chatEvents.seqId),
    limit: args.limit,
  };
}

export const ARCHIVE_ROW_CONTRACT_REVISION = 1;
const ARCHIVE_OBJECT_KEY_PREFIX_PATTERN = "^chat-events/[0-9a-f-]{36}/[0-9]+";
const ARCHIVE_OBJECT_KEY_SUFFIX_PATTERN = "-[0-9a-f]{64}[.]ndjson[.]gz$";
export const LEGACY_ARCHIVE_OBJECT_KEY_PATTERN = `${ARCHIVE_OBJECT_KEY_PREFIX_PATTERN}${ARCHIVE_OBJECT_KEY_SUFFIX_PATTERN}`;
const CURRENT_ARCHIVE_OBJECT_KEY_PATTERN = `${ARCHIVE_OBJECT_KEY_PREFIX_PATTERN}-r${ARCHIVE_ROW_CONTRACT_REVISION.toString()}${ARCHIVE_OBJECT_KEY_SUFFIX_PATTERN}`;
export function isCurrentChatEventSnapshotObjectKey(
  objectKey: string,
): boolean {
  return new RegExp(CURRENT_ARCHIVE_OBJECT_KEY_PATTERN, "u").test(objectKey);
}

export function isLegacyChatEventSnapshotObjectKey(objectKey: string): boolean {
  return new RegExp(LEGACY_ARCHIVE_OBJECT_KEY_PATTERN, "u").test(objectKey);
}

/** Preserve canonical storage when archiving or exporting retained history. */
export function rawChatEventRowFromDbRow(
  row: Pick<
    typeof chatEvents.$inferSelect,
    keyof ReturnType<typeof chatEventRowSelection>
  >,
): ChatEventRow {
  return chatEventRowSchema.parse({
    id: row.id,
    chatThreadId: row.chatThreadId,
    runId: row.runId,
    revokesEventId: row.revokesEventId,
    eventType: row.eventType,
    payload: row.payload,
    ...(row.failureReason === null ? {} : { failureReason: row.failureReason }),
    contextType: row.contextType,
    contextId: row.contextId,
    runEventSequenceNumber: row.runEventSequenceNumber,
    runEventId: row.runEventId,
    seqId: row.seqId,
    createdAt: row.createdAt.toISOString(),
  });
}

export function chatEventRowFromDbRow(
  row: Parameters<typeof rawChatEventRowFromDbRow>[0],
): ChatEventRow {
  return projectRunFailureRow(rawChatEventRowFromDbRow(row));
}

type ChatEventRowsPage =
  | { readonly kind: "thread-not-found" }
  | { readonly kind: "expired" }
  | {
      readonly kind: "ok";
      readonly rows: readonly ChatEventRow[];
      readonly cursor: ChatEventCursor;
      readonly hasMore: boolean;
    };

export interface OwnedThreadArgs {
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
}

type ChatEventRowsArgs = OwnedThreadArgs & { readonly limit: number } & (
    | { readonly sinceSeqId: 0; readonly sinceEventId?: never }
    | {
        readonly sinceSeqId: number;
        readonly sinceEventId: string;
      }
  );

export const ownedThread = (
  threadId: string,
  userId: string,
  orgId: string,
) => {
  return and(
    eq(chatThreads.id, threadId),
    eq(chatThreads.userId, userId),
    chatThreadOrganizationPredicate(orgId),
  );
};

function currentSnapshotJoin() {
  return and(
    eq(chatEventSnapshots.chatThreadId, chatThreads.id),
    eq(
      chatEventSnapshots.archiveSchemaVersion,
      CURRENT_CHAT_EVENT_SCHEMA_VERSION,
    ),
  );
}

export function assertValidSnapshotCursor(cursor: {
  readonly lastSeqId: number | null;
  readonly lastEventId: string | null;
}): number {
  if (
    cursor.lastSeqId === null ||
    !(
      (cursor.lastSeqId === THREAD_START_SEQ_ID &&
        cursor.lastEventId === null) ||
      (cursor.lastSeqId > THREAD_START_SEQ_ID && cursor.lastEventId !== null)
    )
  ) {
    throw new Error("Current Chat Event Snapshot cursor is incomplete");
  }
  return cursor.lastSeqId;
}

export function ownedSnapshotPointer(args: OwnedThreadArgs) {
  return computed(async (get) => {
    const [pointer] = await get(db$)
      .select({
        objectKey: chatEventSnapshots.objectKey,
        lastEventId: chatEventSnapshots.terminalEventId,
        lastSeqId: chatEventSnapshots.terminalSeqId,
      })
      .from(chatThreads)
      .leftJoin(chatEventSnapshots, currentSnapshotJoin())
      .where(ownedThread(args.threadId, args.userId, args.orgId))
      .limit(1);
    if (pointer === undefined) {
      return { kind: "thread-not-found" } as const;
    }
    if (pointer.objectKey === null) {
      return { kind: "snapshot-not-found" } as const;
    }
    return {
      kind: "ok",
      objectKey: pointer.objectKey,
      lastEventId: pointer.lastEventId,
      lastSeqId: assertValidSnapshotCursor(pointer),
    } as const;
  });
}

interface CurrentSnapshotCursor {
  readonly lastEventId: string | null;
  readonly lastSeqId: number | null;
  readonly physicalLastSeqId: number | null;
}

function cursorContinuationSeqId(
  args: ChatEventRowsArgs,
  snapshot: CurrentSnapshotCursor,
): Computed<Promise<number | null>> {
  return computed(async (get) => {
    // Even an empty snapshot can cover physical rows beyond its (0, null) cursor.
    if (
      snapshot.lastSeqId === args.sinceSeqId &&
      snapshot.lastEventId ===
        (args.sinceSeqId === THREAD_START_SEQ_ID ? null : args.sinceEventId)
    ) {
      return snapshot.physicalLastSeqId;
    }
    // A null physical watermark means the left join found no snapshot.
    if (args.sinceSeqId === THREAD_START_SEQ_ID) {
      return snapshot.physicalLastSeqId === null ? THREAD_START_SEQ_ID : null;
    }
    // Retention can keep a revoking input while deleting later archived rows.
    // Once the cursor is old enough, its presence no longer proves a complete tail.
    const behindSnapshot =
      snapshot.physicalLastSeqId !== null &&
      args.sinceSeqId < snapshot.physicalLastSeqId;
    const [physicalCursorRow] = await get(db$)
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, args.threadId),
          eq(chatEvents.seqId, args.sinceSeqId),
          behindSnapshot
            ? gte(chatEvents.createdAt, chatEventRetentionCutoff())
            : undefined,
        ),
      )
      .limit(1);
    return physicalCursorRow?.id === args.sinceEventId ? args.sinceSeqId : null;
  });
}

export function chatThreadEventRows(
  args: ChatEventRowsArgs,
): Computed<Promise<ChatEventRowsPage>> {
  return computed(async (get) => {
    const db = get(db$);
    const [owned] = await db
      .select({
        lastEventId: chatEventSnapshots.terminalEventId,
        lastSeqId: chatEventSnapshots.terminalSeqId,
        physicalLastSeqId: chatEventSnapshots.lastSeqId,
      })
      .from(chatThreads)
      .leftJoin(chatEventSnapshots, currentSnapshotJoin())
      .where(ownedThread(args.threadId, args.userId, args.orgId))
      .limit(1);
    if (!owned) {
      return { kind: "thread-not-found" } as const;
    }
    const continuationSeqId = await get(cursorContinuationSeqId(args, owned));
    if (continuationSeqId === null) {
      return { kind: "expired" } as const;
    }

    const physicalRows = await db
      .select(chatEventRowSelection())
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, args.threadId),
          gt(chatEvents.seqId, continuationSeqId),
        ),
      )
      .orderBy(asc(chatEvents.seqId))
      .limit(args.limit);

    const rows = physicalRows.map(chatEventRowFromDbRow);
    const cursorLast = rows.at(-1);
    const priorCursor: ChatEventCursor =
      args.sinceSeqId === THREAD_START_SEQ_ID
        ? { lastEventId: null, lastSeqId: THREAD_START_SEQ_ID }
        : "sinceEventId" in args && args.sinceEventId !== undefined
          ? {
              lastEventId: args.sinceEventId,
              lastSeqId: args.sinceSeqId,
            }
          : (() => {
              throw new Error("Positive Chat Event cursor is missing its ID");
            })();
    const cursor: ChatEventCursor =
      cursorLast === undefined
        ? priorCursor
        : {
            lastEventId: cursorLast.id,
            lastSeqId: cursorLast.seqId,
          };

    return {
      kind: "ok",
      rows,
      cursor,
      hasMore: physicalRows.length === args.limit,
    } as const;
  });
}
