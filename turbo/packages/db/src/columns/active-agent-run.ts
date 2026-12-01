import { boolean, text, timestamp, uuid } from "drizzle-orm/pg-core";
import { agentRuns } from "../schema/agent-run";

export function activeAgentRunColumns() {
  return {
    runId: uuid("run_id")
      .primaryKey()
      .references(
        () => {
          return agentRuns.id;
        },
        { onDelete: "cascade" },
      ),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    // Immutable after insert and without a foreign key. Null for threadless
    // runs. The unique index makes this row the thread's active-run lock:
    // launch inserts it last, and a conflict means the thread is busy.
    chatThreadId: uuid("chat_thread_id"),
    lastHeartbeatAt: timestamp("last_heartbeat_at").notNull(),
    summary: text("summary"),
    summaryRevision: text("summary_revision"),
    nextAttemptAt: timestamp("next_attempt_at"),
    claimId: uuid("claim_id"),
    claimExpiresAt: timestamp("claim_expires_at"),
    debugRun: boolean("debug_run"),
  };
}
