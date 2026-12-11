import { sql } from "drizzle-orm";
import { integer, pgTable, text, timestamp, uuid } from "drizzle-orm/pg-core";

/**
 * Retired per-run output projection. Current API code keeps the latest result
 * on `active_agent_runs`; this declaration remains only so the physical table
 * stays in place for draining and rollback API versions until it is dropped.
 */
export const runOutputMaterializations = pgTable(
  "chat_output_materializations",
  {
    runId: uuid("run_id").primaryKey(),
    processedThroughSequence: integer("processed_through_sequence")
      .default(-1)
      .notNull(),
    pendingSequenceNumbers: integer("pending_sequence_numbers")
      .array()
      .default(sql`'{}'::integer[]`)
      .notNull(),
    latestResultSequence: integer("latest_result_sequence"),
    latestResultText: text("latest_result_text"),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
);
