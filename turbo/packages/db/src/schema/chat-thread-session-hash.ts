import { pgTable, timestamp, uuid, varchar } from "drizzle-orm/pg-core";
import { chatThreads } from "./chat-thread";

/**
 * Latest native session identity hash per Chat Thread.
 * Holds at most one row per thread (overwritten on each non-proactive Run
 * launch) storing SHA-256 of the Run's framework and credential connection ID.
 * When the next Run computes a different hash, native session reuse is skipped
 * so the guest clears stale framework sessions and recovers from Chat history.
 */
export const chatThreadSessionHashes = pgTable("chat_thread_session_hashes", {
  chatThreadId: uuid("chat_thread_id")
    .primaryKey()
    .references(
      () => {
        return chatThreads.id;
      },
      { onDelete: "cascade" },
    ),
  sessionHash: varchar("session_hash", { length: 64 }).notNull(),
  updatedAt: timestamp("updated_at").defaultNow().notNull(),
});
