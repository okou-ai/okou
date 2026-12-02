import { command, computed } from "ccstate";
import {
  and,
  asc,
  desc,
  eq,
  exists,
  gt,
  gte,
  inArray,
  isNull,
  lt,
  lte,
  or,
  sql,
} from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import {
  chatEventTerminalPredicate,
  chatEvents,
} from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";

import { chatThreadOrganizationPredicate } from "./chat-thread-organization.service";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";

/** Unread candidates read per request: the newest threads within the lookback. */
export const INDICATOR_UNREAD_CANDIDATE_LIMIT = 128;
export const INDICATOR_UNREAD_LOOKBACK_MS = 7 * 24 * 60 * 60 * 1000;

function terminalWatermarkCondition(threadIds: readonly string[]) {
  return and(
    inArray(chatEvents.chatThreadId, [...threadIds]),
    chatEventTerminalPredicate(chatEvents.eventType),
  );
}

interface ChatThreadReadScope {
  readonly orgId: string;
  readonly threadId: string;
  readonly userId: string;
}

export function createChatThreadReadCursor(args: ChatThreadReadScope) {
  return computed(async (get) => {
    const [thread] = await get(db$)
      .select({
        lastReadAt: chatThreads.lastReadAt,
        unreadRevision: chatThreads.unreadRevision,
      })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.id, args.threadId),
          chatThreadOrganizationPredicate(args.orgId),
          eq(chatThreads.userId, args.userId),
        ),
      )
      .limit(1);
    return thread;
  });
}

function latestTerminalWatermark(threadId: string) {
  return computed(async (get) => {
    const rows = await get(db$)
      .selectDistinctOn([chatEvents.chatThreadId], {
        threadId: chatEvents.chatThreadId,
        createdAt: chatEvents.createdAt,
      })
      .from(chatEvents)
      .where(terminalWatermarkCondition([threadId]))
      .orderBy(
        chatEvents.chatThreadId,
        desc(chatEvents.createdAt),
        desc(chatEvents.id),
      );
    return (
      rows[0] && { watermark: rows[0].createdAt, overlapsLaterTerminal: false }
    );
  });
}

function displayedTerminalWatermark(threadId: string, throughEventId: string) {
  return computed(async (get) => {
    const db = get(db$);
    const terminalCondition = terminalWatermarkCondition([threadId]);
    const boundary = db
      .select({ seqId: chatEvents.seqId })
      .from(chatEvents)
      .where(and(terminalCondition, eq(chatEvents.id, throughEventId)))
      .as("displayed_terminal");
    const prefix = db
      .select({ createdAt: chatEvents.createdAt })
      .from(chatEvents)
      .where(and(terminalCondition, lte(chatEvents.seqId, boundary.seqId)))
      .orderBy(desc(chatEvents.createdAt))
      .limit(1)
      .as("displayed_watermark");

    // History has a strict sequence order. A timestamp watermark cannot
    // represent this prefix if it would also cover a later terminal.
    const later = alias(chatEvents, "later_terminal");
    const overlap = db
      .select({ id: later.id })
      .from(later)
      .where(
        and(
          eq(later.chatThreadId, threadId),
          chatEventTerminalPredicate(later.eventType),
          gt(later.seqId, boundary.seqId),
          lte(later.createdAt, prefix.createdAt),
        ),
      );
    const [terminal] = await db
      .select({
        watermark: prefix.createdAt,
        overlapsLaterTerminal: exists(overlap).mapWith(Boolean),
      })
      .from(boundary)
      .crossJoinLateral(prefix);
    return terminal;
  });
}

export function createChatThreadReadPreparation(
  args: ChatThreadReadScope & { readonly throughEventId?: string },
) {
  const thread$ = createChatThreadReadCursor(args);
  const terminal$ =
    args.throughEventId === undefined
      ? latestTerminalWatermark(args.threadId)
      : displayedTerminalWatermark(args.threadId, args.throughEventId);

  return computed(async (get) => {
    const thread = await get(thread$);
    if (!thread) {
      return null;
    }
    const terminal = await get(terminal$);
    return {
      ...thread,
      ...terminal,
    };
  });
}

/** Bounded caller-owned candidates and one terminal watermark query per member. */
export function createWorkspaceThreadReadPreparation(args: {
  readonly userId: string;
  readonly orgId: string;
}) {
  const candidates$ = computed(async (get) => {
    return await get(db$)
      .select({ id: chatThreads.id, lastReadAt: chatThreads.lastReadAt })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.userId, args.userId),
          eq(chatThreads.orgId, args.orgId),
          eq(chatThreads.muted, false),
          gte(
            chatThreads.lastMessageAt,
            new Date(nowDate().getTime() - INDICATOR_UNREAD_LOOKBACK_MS),
          ),
          or(
            isNull(chatThreads.lastReadAt),
            gt(chatThreads.lastMessageAt, chatThreads.lastReadAt),
          ),
        ),
      )
      .orderBy(desc(chatThreads.lastMessageAt), desc(chatThreads.id))
      .limit(INDICATOR_UNREAD_CANDIDATE_LIMIT);
  });
  const watermarks$ = computed(
    async (get): Promise<ReadonlyMap<string, Date>> => {
      const candidates = await get(candidates$);
      if (candidates.length === 0) {
        return new Map();
      }
      const rows = await get(db$)
        .selectDistinctOn([chatEvents.chatThreadId], {
          threadId: chatEvents.chatThreadId,
          createdAt: chatEvents.createdAt,
        })
        .from(chatEvents)
        .where(
          terminalWatermarkCondition(
            candidates.map((candidate) => {
              return candidate.id;
            }),
          ),
        )
        .orderBy(
          chatEvents.chatThreadId,
          desc(chatEvents.createdAt),
          desc(chatEvents.id),
        );
      return new Map(
        rows.map((row) => {
          return [row.threadId, row.createdAt] as const;
        }),
      );
    },
  );

  return computed(async (get) => {
    const candidates = await get(candidates$);
    const watermarks = await get(watermarks$);
    return candidates.flatMap((candidate) => {
      const watermark = watermarks.get(candidate.id);
      return watermark === undefined ||
        (candidate.lastReadAt !== null && watermark <= candidate.lastReadAt)
        ? []
        : [{ threadId: candidate.id, watermark }];
    });
  });
}

/** Advance the prepared cursors atomically and report only the rows changed. */
export const advanceChatThreadReadCursors$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly cursors: readonly {
        readonly threadId: string;
        readonly watermark: Date;
      }[];
      /** Bulk unread actions must not consume a concurrently muted thread. */
      readonly unmutedOnly?: boolean;
      readonly unreadRevision?: string;
    },
    signal: AbortSignal,
  ): Promise<string[]> => {
    signal.throwIfAborted();
    if (args.cursors.length === 0) {
      return [];
    }
    const values = args.cursors.map(({ threadId, watermark }) => {
      return sql`(${threadId}::uuid, ${watermark.toISOString()}::timestamp)`;
    });
    const watermark = sql`prepared_cursor.watermark`;
    const db = set(writeDb$);
    // Recency can reorder the same threads between requests. Lock eligible
    // rows by immutable ID inside the statement before applying the update.
    const eligible = db
      .select({
        id: chatThreads.id,
        watermark: watermark.mapWith(chatThreads.lastReadAt).as("watermark"),
      })
      .from(chatThreads)
      .innerJoin(
        sql`(VALUES ${sql.join(values, sql`, `)}) AS prepared_cursor(thread_id, watermark)`,
        eq(chatThreads.id, sql`prepared_cursor.thread_id`),
      )
      .where(
        and(
          eq(chatThreads.userId, args.userId),
          chatThreadOrganizationPredicate(args.orgId),
          args.unmutedOnly ? eq(chatThreads.muted, false) : undefined,
          args.unreadRevision === undefined
            ? undefined
            : eq(chatThreads.unreadRevision, args.unreadRevision),
          or(
            isNull(chatThreads.lastReadAt),
            lt(chatThreads.lastReadAt, watermark),
          ),
        ),
      )
      .orderBy(asc(chatThreads.id))
      .for("no key update", { of: chatThreads })
      .as("eligible_cursor");
    const updated = await db
      .update(chatThreads)
      .set({ lastReadAt: sql`${eligible.watermark}` })
      .from(eligible)
      .where(eq(chatThreads.id, eligible.id))
      .returning({ id: chatThreads.id });
    signal.throwIfAborted();
    const updatedIds = new Set(
      updated.map(({ id }) => {
        return id;
      }),
    );
    return args.cursors.flatMap(({ threadId }) => {
      return updatedIds.has(threadId.toLowerCase()) ? [threadId] : [];
    });
  },
);
