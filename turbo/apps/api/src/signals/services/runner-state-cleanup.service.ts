import { runnerState } from "@okouai/db/runtime/runner-state";
import { command } from "ccstate";
import { lt } from "drizzle-orm";

import { writeDb$ } from "../external/db";

const STALE_RUNNER_THRESHOLD_MS = 5 * 60 * 1000;

export const cleanupStaleRunnerState$ = command(
  async ({ set }, at: Date, signal: AbortSignal): Promise<void> => {
    await set(writeDb$)
      .delete(runnerState)
      .where(
        lt(
          runnerState.lastSeenAt,
          new Date(at.getTime() - STALE_RUNNER_THRESHOLD_MS),
        ),
      );
    signal.throwIfAborted();
  },
);
