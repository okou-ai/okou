import { sql } from "drizzle-orm";
import {
  index,
  jsonb,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";
import type {
  MailDraftStatus,
  MailProvider,
} from "@okouai/api-contracts/contracts/mail";
import type { MailDraftBounces } from "../jsonb-contracts/mail-draft";
import { chatThreads } from "./chat-thread";
import { connectors } from "./connector";

export type MailConnectorSlug = "gmail" | "google-gmail-mcp" | "outlook-mail";

export const mailDrafts = pgTable(
  "mail_drafts",
  {
    id: uuid("id").primaryKey(),
    chatThreadId: uuid("chat_thread_id").references(
      () => {
        return chatThreads.id;
      },
      { onDelete: "cascade" },
    ),
    connectorId: uuid("connector_id").references(
      () => {
        return connectors.id;
      },
      { onDelete: "set null" },
    ),
    // Exact account links keep their binding even when the FK is cleared.
    // Null denotes ordinary provider selection with legacy sender recovery.
    boundConnectorSlug: text("connector_slug").$type<
      "gmail" | "google-gmail-mcp"
    >(),
    provider: text("provider").$type<MailProvider>().default("gmail").notNull(),
    outlookMessageId: text("outlook_message_id"),
    outlookConversationId: text("outlook_conversation_id"),
    outlookWebLink: text("outlook_web_link"),
    gmailDraftId: text("gmail_draft_id"),
    gmailThreadId: text("gmail_thread_id"),
    gmailMessageId: text("gmail_message_id"),
    sentGmailMessageId: text("sent_gmail_message_id"),
    status: text("status").$type<MailDraftStatus | "trashing" | "trashed">(),
    senderName: text("sender_name"),
    senderAddress: text("sender_address"),
    subject: text("subject"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
    sentAt: timestamp("sent_at"),
    bounces: jsonb("bounces").$type<MailDraftBounces>(),
    /**
     * Next time the minute cron reads the sent thread for bounces; null once
     * the last check has run.
     */
    bounceCheckAt: timestamp("bounce_check_at"),
  },
  (table) => {
    return [
      uniqueIndex("mail_drafts_connector_outlook_message_unique").on(
        table.connectorId,
        table.outlookMessageId,
      ),
      index("idx_mail_drafts_chat_thread").on(table.chatThreadId),
      uniqueIndex("mail_drafts_connector_gmail_draft_unique").on(
        table.connectorId,
        table.gmailDraftId,
      ),
      index("idx_mail_drafts_bounce_check_at")
        .on(table.bounceCheckAt)
        .where(sql`status = 'sent' AND bounce_check_at IS NOT NULL`),
    ];
  },
);

/**
 * One review link's ordered draft membership. Owned through its chat thread;
 * every member is also re-authorized when the reviewer reads it.
 */
export const mailDraftBatches = pgTable(
  "mail_draft_batches",
  {
    id: uuid("id").primaryKey(),
    chatThreadId: uuid("chat_thread_id")
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    title: text("title").notNull(),
    mailDraftIds: uuid("mail_draft_ids").array().notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [index("idx_mail_draft_batches_chat_thread").on(table.chatThreadId)];
  },
);

/**
 * Fire-and-forget outbound Gmail send queue. Rows are deleted atomically when
 * picked by the minute cron so sends are paced per Gmail account without retry.
 */
export const gmailSendQueue = pgTable(
  "gmail_send_queue",
  {
    id: uuid("id").primaryKey(),
    mailDraftId: uuid("mail_draft_id")
      .references(
        () => {
          return mailDrafts.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    connectorId: uuid("connector_id").notNull(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("gmail_send_queue_mail_draft_unique").on(table.mailDraftId),
      index("idx_gmail_send_queue_connector_created").on(
        table.connectorId,
        table.createdAt,
        table.id,
      ),
    ];
  },
);
