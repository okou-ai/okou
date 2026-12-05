import { sql } from "drizzle-orm";
import { index, pgTable, text, uuid } from "drizzle-orm/pg-core";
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
    runId: uuid("run_id")
      .notNull()
      .references(
        () => {
          return agentRuns.id;
        },
        { onDelete: "no action" },
      ),
    // Retired HTTP callback storage. Retained for API versions that still name
    // these columns in INSERT projections; drop them in a later release.
    url: text("url"),
    encryptedSecret: text("encrypted_secret"),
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
