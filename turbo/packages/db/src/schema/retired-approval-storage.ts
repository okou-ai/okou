import {
  index,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";
import { chatThreads } from "./chat-thread";

// Physical schema only. Keep out of the application index and query paths.
// Migrations run before traffic moves. Drop these tables separately after
// outstanding requests, old instances and rollback targets have drained.
export const retiredBrowserAuthorizationRequests = pgTable(
  "browser_authorization_requests",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    requestTokenHash: text("request_token_hash").notNull(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    runId: uuid("run_id").notNull(),
    chatThreadId: uuid("chat_thread_id").notNull(),
    expiresAt: timestamp("expires_at").notNull(),
    completedAt: timestamp("completed_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("uq_browser_authorization_requests_token_hash").on(
        table.requestTokenHash,
      ),
      index("idx_browser_authorization_requests_owner").on(
        table.orgId,
        table.userId,
      ),
      index("idx_browser_authorization_requests_expires").on(table.expiresAt),
    ];
  },
);

export const retiredRemoteApprovalRequests = pgTable(
  "remote_approval_requests",
  {
    id: uuid("id").primaryKey(),
    orgId: text("org_id"),
    userId: text("user_id"),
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
