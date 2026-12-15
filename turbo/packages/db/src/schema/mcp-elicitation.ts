import { index, pgTable, text, timestamp, uuid } from "drizzle-orm/pg-core";
import { chatThreads } from "./chat-thread";

export const mcpElicitations = pgTable(
  "mcp_elicitations",
  {
    id: uuid("id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    chatThreadId: uuid("chat_thread_id")
      .notNull()
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      ),
    connectionId: uuid("connection_id").notNull(),
    operationId: uuid("operation_id"),
    encryptedAnswer: text("encrypted_answer"),
    encryptedInvocation: text("encrypted_invocation").notNull(),
    expiresAt: timestamp("expires_at").notNull(),
  },
  (table) => {
    return [
      index("mcp_elicitations_expires_at_idx").on(table.expiresAt),
      index("mcp_elicitations_chat_thread_id_idx").on(table.chatThreadId),
    ];
  },
);

// Expiring the encrypted form must not make a timed-out operation replayable.
export const mcpDispatchReceipts = pgTable("mcp_dispatch_receipts", {
  id: uuid("id").primaryKey(),
  ownerDigest: text("owner_digest").notNull(),
  inputDigest: text("input_digest").notNull(),
  createdAt: timestamp("created_at").defaultNow().notNull(),
});
