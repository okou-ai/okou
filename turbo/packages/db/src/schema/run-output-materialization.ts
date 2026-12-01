import { integer, pgTable, text } from "drizzle-orm/pg-core";
import { runOutputMaterializationColumns } from "../columns/run-output-materialization";

/**
 * Canonical per-run output projection consumed by terminal callbacks.
 *
 * The physical table keeps its original name so this expansion remains
 * compatible with API versions that still write the chat-only projection.
 */
export const runOutputMaterializations = pgTable(
  "chat_output_materializations",
  {
    ...runOutputMaterializationColumns(),
    latestOutputSequence: integer("latest_output_sequence"),
    latestOutputText: text("latest_output_text"),
  },
);
