import { agentRuns } from "@okouai/db/runtime/agent-run";
import { command } from "ccstate";
import { writeDb$ } from "../signals/external/db";

export const insertBenchmarkRunBatch$ = command(
  async ({ set }, rows: readonly (typeof agentRuns.$inferInsert)[]) => {
    if (rows.length === 0 || rows.length > 500) {
      throw new Error("Benchmark Run batches must contain 1 to 500 rows");
    }
    const db = set(writeDb$);
    await db.insert(agentRuns).values([...rows]);
  },
);
