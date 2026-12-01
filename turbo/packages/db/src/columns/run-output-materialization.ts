import { sql } from "drizzle-orm";
import { integer, text, timestamp, uuid } from "drizzle-orm/pg-core";
import { agentRuns } from "../schema/agent-run";

export function runOutputMaterializationColumns() {
  return {
    runId: uuid("run_id")
      .primaryKey()
      .references(
        () => {
          return agentRuns.id;
        },
        { onDelete: "cascade" },
      ),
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
  };
}
