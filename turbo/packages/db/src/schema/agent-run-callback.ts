import { sql } from "drizzle-orm";
import { index, pgTable, text, timestamp, uuid } from "drizzle-orm/pg-core";
import { agentRunCallbackColumns } from "../columns/agent-run-callback";
import { agentRuns } from "./agent-run";

/**
 * Agent Run Callbacks table
 * Stores callbacks to be invoked when an agent run completes.
 * Used for event-driven notifications (e.g., Slack replies) instead of polling.
 */
export const agentRunCallbacks = pgTable(
  "agent_run_callbacks",
  {
    ...agentRunCallbackColumns(),
    // Unused application columns retained for API versions that still name them
    // in INSERT/UPDATE projections. Drop them physically in a later release.
    lastAttemptAt: timestamp("last_attempt_at"),
    lastError: text("last_error"),
    deliveredAt: timestamp("delivered_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    runId: uuid("run_id")
      .notNull()
      .references(
        () => {
          return agentRuns.id;
        },
        { onDelete: "no action" },
      ),
  },
  (table) => {
    return [
      index("idx_agent_run_callbacks_run_id").on(table.runId),
      index("idx_agent_run_callbacks_pending")
        .on(table.status)
        .where(sql`status = 'pending'`),
    ];
  },
);
