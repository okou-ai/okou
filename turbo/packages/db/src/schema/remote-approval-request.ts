import { pgTable, text, timestamp, uuid, index } from "drizzle-orm/pg-core";
import { chatThreads } from "./chat-thread";

// The action ID also deduplicates a Chat continuation when one was requested.
export const remoteApprovalRequests = pgTable(
  "remote_approval_requests",
  {
    id: uuid("id").primaryKey(),
    // Outgoing APIs write only threadId. Only these legacy rows need an
    // ownership lookup until pending requests from those versions drain.
    orgId: text("org_id"),
    userId: text("user_id"),
    // Only legacy Chat callbacks have a thread and follow its cleanup lifecycle.
    threadId: uuid("thread_id").references(
      () => {
        return chatThreads.id;
      },
      { onDelete: "cascade" },
    ),
    payload: text("payload").notNull(),
    approvedAt: timestamp("approved_at"),
    deniedAt: timestamp("denied_at"),
    createdAt: timestamp("created_at").notNull().defaultNow(),
  },
  (t) => {
    return [index("remote_approval_requests_thread_idx").on(t.threadId)];
  },
);
