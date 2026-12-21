import { pgTable, text, timestamp, uuid, index } from "drizzle-orm/pg-core";
import { chatThreads } from "./chat-thread";

// The same action id also deduplicates the Chat continuation across clients.
export const remoteApprovalRequests = pgTable(
  "remote_approval_requests",
  {
    id: uuid("id").primaryKey(),
    threadId: uuid("thread_id")
      .notNull()
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      ),
    payload: text("payload").notNull(),
    approvedAt: timestamp("approved_at"),
    createdAt: timestamp("created_at").notNull().defaultNow(),
  },
  (t) => {
    return [index("remote_approval_requests_thread_idx").on(t.threadId)];
  },
);
