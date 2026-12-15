import {
  boolean,
  index,
  pgTable,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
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
    isToolApproval: boolean("is_tool_approval").notNull().default(false),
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
