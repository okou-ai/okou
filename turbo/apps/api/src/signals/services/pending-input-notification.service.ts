import { RUNNER_CONTROL_MAX_RUNS } from "@okouai/api-contracts/contracts/runner-control";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  chatEvents,
  chatEventRunlessInputPredicate,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq, exists, gt, isNotNull, notExists, or } from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import { db$ } from "../external/db";
import { sendRunnerControl } from "../external/runner-control";

const runnerControlRunFields = {
  runId: activeAgentRuns.runId,
  hostname: activeAgentRuns.runnerHostname,
  runnerId: activeAgentRuns.runnerId,
  heartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
} as const;

// A hint only. The Runner pulls through loadNextSteerableInput$, which owns
// ordering, eligibility and the steering anchor even after a repeated wake.
function pendingInputCondition() {
  const revoker = alias(chatEvents, "pending_input_revoker");
  const query = new QueryBuilder();
  return and(
    eq(activeAgentRuns.status, "running"),
    isNotNull(activeAgentRuns.triggerSource),
    isNotNull(activeAgentRuns.runnerGroup),
    exists(
      query
        .select({ id: chatEvents.id })
        .from(chatEvents)
        .where(
          and(
            eq(chatEvents.chatThreadId, activeAgentRuns.chatThreadId),
            chatEventRunlessInputPredicate(
              chatEvents.runId,
              chatEvents.eventType,
            ),
            or(
              eq(chatEvents.eventType, "input.prompt"),
              and(
                eq(chatEvents.eventType, "input.budget"),
                eq(chatEvents.contextType, "agent_run"),
                eq(chatEvents.contextId, activeAgentRuns.runId),
              ),
            ),
            notExists(
              query
                .select({ id: revoker.id })
                .from(revoker)
                .where(eq(revoker.revokesEventId, chatEvents.id)),
            ),
          ),
        ),
    ),
  );
}

export const notifyRunningChatRunOfPendingInput$ = command(
  async ({ get }, chatThreadId: string, signal: AbortSignal): Promise<void> => {
    const runs = await get(db$)
      .select(runnerControlRunFields)
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.chatThreadId, chatThreadId),
          pendingInputCondition(),
        ),
      );
    signal.throwIfAborted();
    if (runs.length > 0) {
      await sendRunnerControl(runs, { path: "runs/active-input" }, signal);
    }
  },
);

/** Recover missed hints without waiting for another input or a reconnect.
 * The active Run key and EXISTS yield one row even for several pending events. */
export const reannouncePendingInputs$ = command(
  async ({ get }, signal: AbortSignal): Promise<void> => {
    const db = get(db$);
    let after: string | undefined;
    for (;;) {
      const runs = await db
        .select(runnerControlRunFields)
        .from(activeAgentRuns)
        .where(
          and(
            after === undefined ? undefined : gt(activeAgentRuns.runId, after),
            pendingInputCondition(),
          ),
        )
        .orderBy(activeAgentRuns.runId)
        .limit(RUNNER_CONTROL_MAX_RUNS);
      signal.throwIfAborted();
      const last = runs.at(-1);
      if (!last) {
        return;
      }
      await sendRunnerControl(runs, { path: "runs/active-input" }, signal);
      if (runs.length < RUNNER_CONTROL_MAX_RUNS) {
        return;
      }
      after = last.runId;
    }
  },
);
