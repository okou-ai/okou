import { index, pgTable, text, timestamp, uuid } from "drizzle-orm/pg-core";

// Temporary inputs are deliberately outside the durable, owner-wide file
// library. The input's immutable claim determines which Run can read them.
// Keep cleanup records even when the owning chat is removed.
export const gmailRunAttachments = pgTable(
  "gmail_run_attachments",
  {
    id: uuid("id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    chatThreadId: uuid("chat_thread_id").notNull(),
    inputEventId: uuid("input_event_id").notNull(),
    filename: text("filename").notNull(),
    expiresAt: timestamp("expires_at").notNull(),
  },
  (table) => {
    return [
      index("gmail_run_attachments_input_idx").on(table.inputEventId),
      index("gmail_run_attachments_expiry_idx").on(table.expiresAt),
    ];
  },
);
