import {
  RUNNER_JOB_TERMINAL_GRACE_MS,
  type RunnerCancellationResponse,
} from "@okouai/api-contracts/contracts/runners";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { lastThreadRunMeta } from "@okouai/db/schema/last-thread-run-meta";
import { computed } from "ccstate";
import { and, eq, gt, lte } from "drizzle-orm";

import { now } from "../../lib/time";
import type { SandboxAuth } from "../../types/auth";
import { db$ } from "../external/db";

/** The signed Run identity remains verifiable after its history has been erased. */
export function createRunCancellationState(
  auth: SandboxAuth,
  expected: {
    readonly runnerGroup: string;
    readonly runnerId: string;
    readonly heartbeatGeneration: number;
  },
) {
  return computed(async (get): Promise<RunnerCancellationResponse> => {
    const db = get(db$);
    // Do not filter by owner or claim: a mismatch is not physical absence.
    const [run] = await db
      .select({
        userId: activeAgentRuns.userId,
        orgId: activeAgentRuns.orgId,
        runnerGroup: activeAgentRuns.runnerGroup,
        runnerId: activeAgentRuns.runnerId,
        heartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
        mode: activeAgentRuns.runnerCancellationMode,
      })
      .from(activeAgentRuns)
      .where(eq(activeAgentRuns.runId, auth.runId));

    const identity = { protocolVersion: 1 as const, runId: auth.runId };
    if (!run) {
      const gone = { ...identity, state: "gone" as const };
      if (!auth.threadId) {
        return gone;
      }

      // Completion releases the slot before the Guest receives the response.
      // A "gone" poll would hard-stop the Guest during that handoff.
      const at = now();
      const [terminal] = await db
        .select({ eventType: chatEvents.eventType })
        .from(chatEvents)
        .innerJoin(
          lastThreadRunMeta,
          and(
            eq(lastThreadRunMeta.chatThreadId, chatEvents.chatThreadId),
            eq(lastThreadRunMeta.lastRunId, chatEvents.runId),
          ),
        )
        .where(
          and(
            eq(chatEvents.runId, auth.runId),
            eq(chatEvents.chatThreadId, auth.threadId),
            chatEventTerminalPredicate(chatEvents.eventType),
            eq(lastThreadRunMeta.userId, auth.userId),
            eq(lastThreadRunMeta.orgId, auth.orgId),
            eq(lastThreadRunMeta.runnerGroup, expected.runnerGroup),
            eq(lastThreadRunMeta.runnerId, expected.runnerId),
            eq(
              lastThreadRunMeta.runnerHeartbeatGeneration,
              expected.heartbeatGeneration,
            ),
            gt(
              lastThreadRunMeta.completedAt,
              new Date(at - RUNNER_JOB_TERMINAL_GRACE_MS),
            ),
            lte(lastThreadRunMeta.completedAt, new Date(at)),
          ),
        );
      return terminal?.eventType === "run.completed" ||
        terminal?.eventType === "run.failed"
        ? { ...identity, state: "present", mode: null }
        : gone;
    }
    const claimMatches =
      (run.runnerId === null && run.heartbeatGeneration === null) ||
      (run.runnerId === expected.runnerId &&
        run.heartbeatGeneration === expected.heartbeatGeneration);
    if (
      run.userId !== auth.userId ||
      run.orgId !== auth.orgId ||
      run.runnerGroup !== expected.runnerGroup ||
      !claimMatches
    ) {
      return { ...identity, state: "unavailable" };
    }
    return {
      ...identity,
      state: "present",
      mode: run.mode,
    };
  });
}
