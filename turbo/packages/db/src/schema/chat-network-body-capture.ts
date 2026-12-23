import { index, pgTable, timestamp, uuid } from "drizzle-orm/pg-core";

import { chatThreads } from "./chat-thread";

// Migration schema only. Drop after older APIs that enqueue or pick these
// rows have drained and are excluded from rollback.
export const chatNetworkBodyCaptures = pgTable(
  "chat_network_body_captures",
  {
    chatEventId: uuid("chat_event_id").primaryKey(),
    chatThreadId: uuid("chat_thread_id")
      .notNull()
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      ),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("chat_network_body_captures_chat_thread_idx").on(
        table.chatThreadId,
      ),
    ];
  },
);
