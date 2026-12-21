import { sql } from "drizzle-orm";
import {
  check,
  jsonb,
  pgTable,
  text,
  integer,
  timestamp,
  uniqueIndex,
} from "drizzle-orm/pg-core";
import type {
  ComposerDraftAttachments,
  ComposerDraftUserMessage,
} from "@okouai/db/jsonb-contracts/composer-draft";

export const composerDrafts = pgTable(
  "agent_drafts",
  {
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    /** Canonical rich document for the member's saved draft. */
    draftUserMessage:
      jsonb("draft_user_message").$type<ComposerDraftUserMessage>(),
    draftAttachments:
      jsonb("draft_attachments").$type<ComposerDraftAttachments>(),
    // Only realtime drafts retain an empty row. Its epoch fences late pre-send writes.
    draftYdoc: text("draft_ydoc"),
    draftEpoch: integer("draft_epoch").notNull().default(0),
    draftRevision: integer("draft_revision").notNull().default(0),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return {
      userOrgIdx: uniqueIndex("idx_agent_drafts_user_org").on(
        table.userId,
        table.orgId,
      ),
      draftUserMessageCheck: check(
        "agent_drafts_draft_user_message_check",
        sql`${table.draftUserMessage} IS NOT NULL
          OR COALESCE(${table.draftAttachments}, '[]'::jsonb) = '[]'::jsonb`,
      ),
    };
  },
);
