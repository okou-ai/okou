import { index, pgTable, timestamp, uuid } from "drizzle-orm/pg-core";

import { chatThreads } from "./chat-thread";

// The outgoing API queries this table when it picks a queued prompt.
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
