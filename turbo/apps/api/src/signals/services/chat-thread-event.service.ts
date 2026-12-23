import { db$ } from "../external/db";

import {
  modelSettingsPatchSchema,
  modelSettingsSchema,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { and, asc, eq, gt, lte, notExists, sql } from "drizzle-orm";
import { alias, unionAll } from "drizzle-orm/pg-core";
import type { SelectResultFields } from "drizzle-orm/query-builders/select.types";
import { chatThreadWorkspaceSchema } from "@okouai/api-contracts/validators/chat-threads";
import type {
  ChatThreadEvent,
  ChatThreadServiceTier,
  CodexServiceTier,
} from "@okouai/api-contracts/contracts/chat-threads";

import { chatThreadEvents } from "@okouai/db/schema/chat-thread-event";
import { chatThreadSnapshots } from "@okouai/db/schema/chat-thread-snapshot";

import { command, computed } from "ccstate";

const CHAT_THREAD_EVENTS_PAGE_SIZE = 1000;
const cursorChatThreadEvent = alias(
  chatThreadEvents,
  "cursor_chat_thread_event",
);

const chatThreadSnapshotPointerSelection = {
  objectKey: chatThreadSnapshots.objectKey,
  latestEventId: chatThreadSnapshots.latestEventId,
  latestSeqId: chatThreadSnapshots.latestEventSeqId,
} as const;

/** The same pointer columns, with the scope and fence needed by compaction. */
export function chatThreadSnapshotHeadSelection() {
  return {
    userId: chatThreadSnapshots.userId,
    orgId: chatThreadSnapshots.orgId,
    latestEventId: chatThreadSnapshotPointerSelection.latestEventId,
    latestEventSeqId: chatThreadSnapshotPointerSelection.latestSeqId,
    objectKey: chatThreadSnapshotPointerSelection.objectKey,
    contentDigest: chatThreadSnapshots.contentDigest,
    updatedAt: chatThreadSnapshots.updatedAt,
  };
}

/**
 * Returns the caller's R2 snapshot pointer, or null when the scope has no
 * snapshot row yet (compaction only publishes scopes that own chat threads).
 */
export function getChatThreadSnapshot(args: {
  readonly userId: string;
  readonly orgId: string;
}) {
  return computed(
    async (
      get,
    ): Promise<{
      readonly objectKey: string;
      readonly latestEventId: string | null;
      readonly latestSeqId: number | null;
    } | null> => {
      const [snapshot] = await get(db$)
        .select(chatThreadSnapshotPointerSelection)
        .from(chatThreadSnapshots)
        .where(
          and(
            eq(chatThreadSnapshots.userId, args.userId),
            eq(chatThreadSnapshots.orgId, args.orgId),
          ),
        )
        .limit(1);
      if (!snapshot) {
        return null;
      }
      if (!snapshot.objectKey) {
        // The R2 backfill drained every legacy JSONB row (#36375) and compaction
        // only publishes rows with an object key.
        throw new Error("Chat thread snapshot row has no R2 object key");
      }
      return {
        objectKey: snapshot.objectKey,
        latestEventId: snapshot.latestEventId,
        latestSeqId: snapshot.latestSeqId,
      };
    },
  );
}

const chatThreadEventSelection = Object.freeze({
  id: chatThreadEvents.id,
  seqId: chatThreadEvents.seqId,
  kind: chatThreadEvents.kind,
  projectId: chatThreadEvents.projectId,
  chatThreadId: chatThreadEvents.chatThreadId,
  title: chatThreadEvents.title,
  pinOrder: chatThreadEvents.pinOrder,
  muted: chatThreadEvents.muted,
  hasDraft: chatThreadEvents.hasDraft,
  hidden: chatThreadEvents.hidden,
  selectedModel: chatThreadEvents.selectedModel,
  modelSettings: chatThreadEvents.modelSettings,
  modelSettingsPatch: chatThreadEvents.modelSettingsPatch,
  serviceTier: chatThreadEvents.serviceTier,
  workspace: chatThreadEvents.workspace,
  createdAt: chatThreadEvents.createdAt,
});

type ChatThreadEventRow = SelectResultFields<typeof chatThreadEventSelection>;

export function chatThreadServiceTierFromCodex(
  codexServiceTier: CodexServiceTier | null,
): ChatThreadServiceTier | null {
  return codexServiceTier === "fast" ? "priority" : (codexServiceTier ?? null);
}

function toApiChatThreadEvent(row: ChatThreadEventRow): ChatThreadEvent {
  const event: Omit<ChatThreadEvent, "kind" | "projectId"> = {
    id: row.id,
    seqId: row.seqId,
    chatThreadId: row.chatThreadId,
    title: row.title,
    pinOrder: row.pinOrder,
    ...(row.hasDraft === null ? {} : { hasDraft: row.hasDraft }),
    ...(row.muted === null ? {} : { muted: row.muted }),
    ...(row.hidden === null ? {} : { hidden: row.hidden }),
    selectedModel: row.selectedModel,
    ...(row.modelSettings === null
      ? {}
      : { modelSettings: modelSettingsSchema.parse(row.modelSettings) }),
    ...(row.modelSettingsPatch === null
      ? {}
      : {
          modelSettingsPatch: modelSettingsPatchSchema.parse(
            row.modelSettingsPatch,
          ),
        }),
    serviceTier: row.serviceTier,
    computerUseHostId: null,
    cloudBrowserEnabled: true,
    createdAt: row.createdAt.toISOString(),
  };
  if (row.kind === "created") {
    return {
      ...event,
      kind: "created",
      projectId: row.projectId,
      workspace: chatThreadWorkspaceSchema.nullable().parse(row.workspace),
    };
  }
  if (row.kind === "project_updated") {
    return { ...event, kind: "project_updated", projectId: row.projectId };
  }
  if (row.kind === "workspace_updated") {
    return {
      ...event,
      kind: "sort_touched",
      workspace: chatThreadWorkspaceSchema.nullable().parse(row.workspace),
    };
  }
  return {
    ...event,
    kind: row.kind === "agent_reassigned" ? "sort_touched" : row.kind,
  };
}

/** Read the same wire events as Web, bounded by the selected compaction frontier. */
export const chatThreadReplayPage$ = command(
  async (
    { get },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly after: number;
      readonly through: number;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const rows = await get(db$)
      .select(chatThreadEventSelection)
      .from(chatThreadEvents)
      .where(
        and(
          eq(chatThreadEvents.userId, args.userId),
          eq(chatThreadEvents.orgId, args.orgId),
          gt(chatThreadEvents.seqId, args.after),
          lte(chatThreadEvents.seqId, args.through),
        ),
      )
      .orderBy(asc(chatThreadEvents.seqId))
      .limit(CHAT_THREAD_EVENTS_PAGE_SIZE);
    signal.throwIfAborted();
    return rows.map(toApiChatThreadEvent);
  },
);

function chatThreadEventRowsAfterCursor(args: {
  readonly userId: string;
  readonly orgId: string;
  readonly sinceSeqId: number;
}) {
  return computed(
    async (get): Promise<readonly ChatThreadEventRow[] | null> => {
      const db = get(db$);
      const validCursor = db.$with("valid_cursor").as(
        unionAll(
          db
            .select({ seqId: cursorChatThreadEvent.seqId })
            .from(cursorChatThreadEvent)
            .where(
              and(
                eq(cursorChatThreadEvent.userId, args.userId),
                eq(cursorChatThreadEvent.orgId, args.orgId),
                eq(cursorChatThreadEvent.seqId, args.sinceSeqId),
                // Snapshot advancement must not invalidate retained event cursors.
                // Exclude only the exact watermark so the union branches stay disjoint.
                notExists(
                  db
                    .select({ userId: chatThreadSnapshots.userId })
                    .from(chatThreadSnapshots)
                    .where(
                      and(
                        eq(chatThreadSnapshots.userId, args.userId),
                        eq(chatThreadSnapshots.orgId, args.orgId),
                        eq(
                          chatThreadSnapshots.latestEventSeqId,
                          args.sinceSeqId,
                        ),
                      ),
                    ),
                ),
              ),
            ),
          db
            .select({
              seqId: sql`${chatThreadSnapshots.latestEventSeqId}`
                .mapWith(chatThreadEvents.seqId)
                .as("seq_id"),
            })
            .from(chatThreadSnapshots)
            .where(
              and(
                eq(chatThreadSnapshots.userId, args.userId),
                eq(chatThreadSnapshots.orgId, args.orgId),
                eq(chatThreadSnapshots.latestEventSeqId, args.sinceSeqId),
              ),
            ),
        ),
      );

      // Validation and page selection share one statement snapshot so a cursor
      // cannot cross an append or compaction boundary between the two checks.
      const cursorRows = await db
        .with(validCursor)
        .select({ event: chatThreadEventSelection })
        .from(validCursor)
        .leftJoin(
          chatThreadEvents,
          and(
            eq(chatThreadEvents.userId, args.userId),
            eq(chatThreadEvents.orgId, args.orgId),
            gt(chatThreadEvents.seqId, validCursor.seqId),
          ),
        )
        .orderBy(asc(chatThreadEvents.seqId))
        .limit(CHAT_THREAD_EVENTS_PAGE_SIZE + 1);
      if (cursorRows.length === 0) {
        return null;
      }
      return cursorRows.flatMap((row) => {
        return row.event ? [row.event] : [];
      });
    },
  );
}

export function getChatThreadEventsSince(args: {
  readonly userId: string;
  readonly orgId: string;
  readonly sinceSeqId?: number;
}) {
  const cursorRows$ =
    args.sinceSeqId === undefined
      ? null
      : chatThreadEventRowsAfterCursor({
          userId: args.userId,
          orgId: args.orgId,
          sinceSeqId: args.sinceSeqId,
        });
  return computed(
    async (
      get,
    ): Promise<
      | {
          readonly kind: "ok";
          readonly events: readonly ChatThreadEvent[];
          readonly hasMore: boolean;
        }
      | { readonly kind: "expired" }
    > => {
      const db = get(db$);
      let rows: readonly ChatThreadEventRow[];
      if (cursorRows$ !== null) {
        const cursorRows = await get(cursorRows$);
        if (cursorRows === null) {
          return { kind: "expired" };
        }
        rows = cursorRows;
      } else {
        rows = await db
          .select(chatThreadEventSelection)
          .from(chatThreadEvents)
          .where(
            and(
              eq(chatThreadEvents.userId, args.userId),
              eq(chatThreadEvents.orgId, args.orgId),
            ),
          )
          .orderBy(asc(chatThreadEvents.seqId))
          .limit(CHAT_THREAD_EVENTS_PAGE_SIZE + 1);
      }

      return {
        kind: "ok",
        events: rows
          .slice(0, CHAT_THREAD_EVENTS_PAGE_SIZE)
          .map(toApiChatThreadEvent),
        hasMore: rows.length > CHAT_THREAD_EVENTS_PAGE_SIZE,
      };
    },
  );
}
