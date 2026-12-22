import type { LastThreadRunFollowup } from "@okouai/db/jsonb-contracts/chat-thread";
import type { RunActivitySnapshot } from "@okouai/db/jsonb-contracts/run-activity";
import {
  bigint,
  index,
  jsonb,
  text,
  pgTable,
  timestamp,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";
import { chatThreads } from "./chat-thread";

/**
 * Latest activity and terminal routing metadata per Chat Thread. The first
 * live snapshot may arrive before the thread has a terminal Run, in which
 * case lastRunId and completedAt are both null until completion.
 * Holds at most one row per thread (overwritten when a Run reaches completed,
 * failed, or cancelled) so warm Runner reuse can read predecessor placement
 * hints after the Run's active row is gone, without adding backend-only
 * columns to `chat_threads` / thread snapshots.
 */
export const lastThreadRunMeta = pgTable(
  "last_thread_run_meta",
  {
    chatThreadId: uuid("chat_thread_id")
      .primaryKey()
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      ),
    lastRunId: uuid("last_run_id"),
    userId: text("user_id"),
    orgId: text("org_id"),
    activity: jsonb("activity").$type<RunActivitySnapshot>(),
    // NULL leaves generation open. An explicit "none" completes it for this Run.
    followup: jsonb("followup").$type<LastThreadRunFollowup>(),
    runnerGroup: varchar("runner_group", { length: 255 }),
    runnerProfile: varchar("runner_profile", { length: 64 }),
    runnerId: uuid("runner_id"),
    runnerHeartbeatGeneration: bigint("runner_heartbeat_generation", {
      mode: "number",
    }),
    runnerHostname: varchar("runner_hostname", { length: 255 }),
    completedAt: timestamp("completed_at"),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("last_thread_run_meta_user_org_idx").on(table.userId, table.orgId),
    ];
  },
);
