import { db$, writeDb$ } from "../external/db";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { command } from "ccstate";
import { and, eq, isNull, sql } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import type { UnacceptedRunOwner } from "./agent-run-terminal-transition.service";

export interface DirectRunTarget extends UnacceptedRunOwner {
  readonly hostname: string;
}

interface DirectRunOwnerSelection {
  readonly runId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly target: DirectRunTarget;
  readonly previous: UnacceptedRunOwner | null;
}

export const selectDirectRunOwner$ = command(
  async (
    { set },
    args: DirectRunOwnerSelection,
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const at = nowDate();
    // The active owner row alone decides the transition.
    const [row] = await db
      .update(activeAgentRuns)
      .set({
        lastHeartbeatAt: at,
        status: "running",
        startedAt: args.previous ? sql`${activeAgentRuns.startedAt}` : at,
        runnerId: args.target.runnerId,
        irohTransport: null,
        runnerHeartbeatGeneration: args.target.heartbeatGeneration,
        runnerHostname: args.target.hostname,
        cancellationRecoveryCompleted: false,
      })
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.userId, args.userId),
          eq(activeAgentRuns.orgId, args.orgId),
          eq(activeAgentRuns.status, args.previous ? "running" : "pending"),
          args.previous
            ? and(
                eq(activeAgentRuns.runnerId, args.previous.runnerId),
                eq(
                  activeAgentRuns.runnerHeartbeatGeneration,
                  args.previous.heartbeatGeneration,
                ),
              )
            : and(
                isNull(activeAgentRuns.runnerId),
                isNull(activeAgentRuns.runnerHeartbeatGeneration),
              ),
        ),
      )
      .returning({ runId: activeAgentRuns.runId });
    if (signal.aborted) {
      // The caller needs a successful receipt for diagnostics even on abort.
      if (row !== undefined) {
        return true;
      }
      signal.throwIfAborted();
    }
    return row !== undefined;
  },
);

/** Read the Run's current owner while its active row exists. */
export const readDirectRunState$ = command(
  async ({ get }, runId: string, signal: AbortSignal) => {
    const [run] = await get(db$)
      .select({
        status: activeAgentRuns.status,
        runnerId: activeAgentRuns.runnerId,
        heartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
      })
      .from(activeAgentRuns)
      .where(eq(activeAgentRuns.runId, runId));
    signal.throwIfAborted();
    return run;
  },
);
