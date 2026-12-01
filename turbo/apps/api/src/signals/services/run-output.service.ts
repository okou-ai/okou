import { lte, sql } from "drizzle-orm";
import { runOutputMaterializations } from "@okouai/db/runtime/run-output-materialization";

import { writeDb$ } from "../external/db";
import { command } from "ccstate";
import { nowDate } from "../../lib/time";

export interface RunOutputCandidate {
  readonly sequenceNumber: number;
  readonly content: string;
}

/** The admitted-output owner observes cancellation after recording this attempt. */
export const upsertRunOutputMaterialization$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly latestResult: RunOutputCandidate | null;
    },
  ): Promise<void> => {
    const { runId, latestResult } = args;
    if (latestResult !== null) {
      const db = set(writeDb$);
      const updatedAt = nowDate();
      await db
        .insert(runOutputMaterializations)
        .values({
          runId,
          latestResultSequence: latestResult.sequenceNumber,
          latestResultText: latestResult.content,
          updatedAt,
        })
        .onConflictDoUpdate({
          target: runOutputMaterializations.runId,
          set: {
            latestResultSequence: sql`case when ${lte(sql`coalesce(${runOutputMaterializations.latestResultSequence}, -1)`, latestResult.sequenceNumber)} then ${latestResult.sequenceNumber} else ${runOutputMaterializations.latestResultSequence} end`,
            latestResultText: sql`case when ${lte(sql`coalesce(${runOutputMaterializations.latestResultSequence}, -1)`, latestResult.sequenceNumber)} then ${latestResult.content} else ${runOutputMaterializations.latestResultText} end`,
            updatedAt,
          },
        });
    }
  },
);
