import {
  index,
  jsonb,
  pgTable,
  primaryKey,
  text,
  integer,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

import type {
  ChatThreadDraftAttachments,
  ChatThreadDraftReplacement,
  ChatThreadDraftUserMessage,
} from "@okouai/db/jsonb-contracts/chat-thread";

/**
 * Thread composer draft, stored off the hot `chat_threads` row.
 *
 * Repeated saves only update the draft. The owner's empty/nonempty transitions
 * also publish a sidebar event and change chat_threads.has_draft atomically.
 * Legacy clears delete the row, while realtime clears keep the epoch and Y.Doc.
 * There is no FK so ordinary typing does not lock the parent thread (#36173).
 * Deletion removes the drafts, and reads scope them to a live parent.
 */
export const chatThreadDrafts = pgTable(
  "chat_thread_drafts",
  {
    chatThreadId: uuid("chat_thread_id").notNull(),
    /** A legacy workspace member can have a separate private draft. */
    userId: text("user_id").notNull(),
    /** Canonical rich document for the thread composer's saved draft. */
    draftUserMessage: jsonb("draft_user_message")
      .$type<ChatThreadDraftUserMessage>()
      .notNull(),
    /**
     * Draft attachment metadata for the thread's composer. Only completed
     * uploads. Null when no draft attachments are saved.
     */
    draftAttachments:
      jsonb("draft_attachments").$type<ChatThreadDraftAttachments>(),
    // Only realtime drafts retain an empty row. Its epoch fences late pre-send writes.
    draftYdoc: text("draft_ydoc"),
    draftEpoch: integer("draft_epoch").notNull().default(0),
    draftRevision: integer("draft_revision").notNull().default(0),
    // Last conditional replacement. Only its ID and edit revision survive delivery.
    draftReplacement:
      jsonb("draft_replacement").$type<ChatThreadDraftReplacement>(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      primaryKey({
        name: "chat_thread_drafts_chat_thread_id_user_id_pk",
        columns: [table.chatThreadId, table.userId],
      }),
      index("idx_chat_thread_drafts_user").on(table.userId),
    ];
  },
);
