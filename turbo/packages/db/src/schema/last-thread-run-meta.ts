import { bigint, pgTable, timestamp, uuid, varchar } from "drizzle-orm/pg-core";
import { chatThreads } from "./chat-thread";

/**
 * Latest terminal Run routing metadata per Chat Thread.
 * Holds at most one row per thread (overwritten when a Run reaches completed,
 * failed, or cancelled) so warm Runner reuse can read predecessor placement
 * hints after the Run's active row is gone, without adding backend-only
 * columns to `chat_threads` / thread snapshots.
 */
export const lastThreadRunMeta = pgTable("last_thread_run_meta", {
  chatThreadId: uuid("chat_thread_id")
    .primaryKey()
    .references(
      () => {
        return chatThreads.id;
      },
      { onDelete: "cascade" },
    ),
  lastRunId: uuid("last_run_id").notNull(),
  runnerGroup: varchar("runner_group", { length: 255 }),
  runnerProfile: varchar("runner_profile", { length: 64 }),
  runnerId: uuid("runner_id"),
  runnerHeartbeatGeneration: bigint("runner_heartbeat_generation", {
    mode: "number",
  }),
  runnerHostname: varchar("runner_hostname", { length: 255 }),
  completedAt: timestamp("completed_at").notNull(),
  updatedAt: timestamp("updated_at").defaultNow().notNull(),
});
