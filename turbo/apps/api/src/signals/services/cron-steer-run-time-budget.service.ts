import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command } from "ccstate";
import { and, eq, isNotNull, lte } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  persistRunBudgetInput$,
  type RunBudgetCandidate,
} from "./run-budget-input.service";
import { notifyRunningChatRunOfPendingInput$ } from "./pending-input-notification.service";

const RUN_TIME_BUDGET_LIMIT_MS = 120 * 60 * 1000;
const RUN_TIME_BUDGET_REMAINING_MS = 5 * 60 * 1000;
export const RUN_TIME_BUDGET_STEER_AT_MS =
  RUN_TIME_BUDGET_LIMIT_MS - RUN_TIME_BUDGET_REMAINING_MS;
/**
 * A run leaves the window as soon as the runner terminates it at the hard
 * limit, so the scan only ever sees runs inside a five-minute band.
 */
const RUN_TIME_BUDGET_SCAN_LIMIT = 100;

const loadRunTimeBudgetCandidates$ = command(
  async (
    { get },
    startedBefore: Date,
    signal: AbortSignal,
  ): Promise<readonly RunBudgetCandidate[]> => {
    const db = get(db$);

    const rows = await db
      .select({
        runId: activeAgentRuns.runId,
        chatThreadId: chatThreads.id,
      })
      .from(activeAgentRuns)
      .innerJoin(chatThreads, eq(chatThreads.id, activeAgentRuns.chatThreadId))
      .where(
        and(
          eq(activeAgentRuns.status, "running"),
          lte(activeAgentRuns.startedAt, startedBefore),
          isNotNull(activeAgentRuns.triggerSource),
        ),
      )
      .orderBy(activeAgentRuns.startedAt)
      .limit(RUN_TIME_BUDGET_SCAN_LIMIT);
    signal.throwIfAborted();
    return rows;
  },
);

/** The authenticated Run heartbeat and scheduled sweep share one append path. */
export const steerRunNearTimeBudget$ = command(
  async ({ set }, candidate: RunBudgetCandidate, signal: AbortSignal) => {
    const createdAt = nowDate();
    const inserted = await set(
      persistRunBudgetInput$,
      {
        candidate,
        budget: {
          kind: "time",
          startedBefore: new Date(
            createdAt.getTime() - RUN_TIME_BUDGET_STEER_AT_MS,
          ),
        },
        createdAt,
      },
      signal,
    );
    signal.throwIfAborted();
    await set(
      notifyRunningChatRunOfPendingInput$,
      candidate.chatThreadId,
      signal,
    );
    signal.throwIfAborted();
    return inserted;
  },
);

const steerOwnedRunsNearTimeBudget$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<{ readonly scanned: number; readonly steered: number }> => {
    const createdAt = nowDate();
    const startedBefore = new Date(
      createdAt.getTime() - RUN_TIME_BUDGET_STEER_AT_MS,
    );
    const candidates = await set(
      loadRunTimeBudgetCandidates$,
      startedBefore,
      signal,
    );
    signal.throwIfAborted();

    let steered = 0;
    for (const candidate of candidates) {
      if (await set(steerRunNearTimeBudget$, candidate, signal)) {
        steered += 1;
      }
      signal.throwIfAborted();
    }

    return { scanned: candidates.length, steered };
  },
);

/**
 * Steer every chat run that reached its time budget. A run stays a candidate
 * until it ends, so an unclaimed steer is re-announced to the runner on the
 * next scan.
 */
export const steerRunsNearTimeBudget$ = command(
  async ({ set }, signal: AbortSignal) => {
    return await set(steerOwnedRunsNearTimeBudget$, signal);
  },
);
