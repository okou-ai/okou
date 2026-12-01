import { pgTable } from "drizzle-orm/pg-core";
import { runOutputMaterializationColumns } from "../columns/run-output-materialization";

/** Application mapping. Retired columns are owned by the physical schema until the follow-up DDL. */
export const runOutputMaterializations = pgTable(
  "chat_output_materializations",
  runOutputMaterializationColumns(),
);
