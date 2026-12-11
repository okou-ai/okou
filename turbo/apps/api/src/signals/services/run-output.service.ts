import { and, eq, lte, sql } from "drizzle-orm";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";

import { writeDb$ } from "../external/db";
import { command } from "ccstate";

export interface RunOutputCandidate {
  readonly sequenceNumber: number;
  readonly content: string;
}

/**
 * Keep the newest `result` event on the active row; an equal or greater
 * sequence replaces it. A Run whose row is already gone has finished its
 * terminal callback, so its late result has no reader and is not stored.
 * The admitted-output owner observes cancellation after recording this attempt.
 */
export const recordActiveRunLatestResult$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly latestResult: RunOutputCandidate | null;
    },
  ): Promise<void> => {
    const { runId, latestResult } = args;
    if (latestResult !== null) {
      await set(writeDb$)
        .update(activeAgentRuns)
        .set({
          latestResultSequence: latestResult.sequenceNumber,
          latestResultText: latestResult.content,
        })
        .where(
          and(
            eq(activeAgentRuns.runId, runId),
            lte(
              sql`coalesce(${activeAgentRuns.latestResultSequence}, -1)`,
              latestResult.sequenceNumber,
            ),
          ),
        );
    }
  },
);
