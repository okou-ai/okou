import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command } from "ccstate";
import { and, eq, exists, isNotNull, lte } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { parseRawRows } from "../../lib/db-raw-rows";
import {
  appendCanonicalChatEventsSql,
  chatEventCommandResultSchema,
  type PreparedChatEventRow,
} from "./chat-event-append.service";

import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { runTimeBudgetEventIdForRun } from "./assistant-event-id";
import { notifyRunningChatRunOfPendingInput$ } from "./chat-thread-queue-drain.service";
import { createUserMessageDocument } from "./chat-user-message.service";

const RUN_TIME_BUDGET_LIMIT_MS = 120 * 60 * 1000;
const RUN_TIME_BUDGET_REMAINING_MS = 5 * 60 * 1000;
export const RUN_TIME_BUDGET_STEER_AT_MS =
  RUN_TIME_BUDGET_LIMIT_MS - RUN_TIME_BUDGET_REMAINING_MS;
/**
 * A run leaves the window as soon as the runner terminates it at the hard
 * limit, so the scan only ever sees runs inside a five-minute band.
 */
const RUN_TIME_BUDGET_SCAN_LIMIT = 100;

const RUN_TIME_BUDGET_MESSAGE = `This runner has a hard maximum runtime of 2 hours. The current run has been active for 115 minutes, leaving approximately 5 minutes before it is terminated.

A normal completion provides a reliable handoff for the next run. The handoff includes completed work, current state, verification performed, remaining work, and blockers.

Use the remaining time to leave the task in a resumable state and finish this turn normally.`;

interface RunTimeBudgetCandidate {
  readonly runId: string;
  readonly chatThreadId: string;
}

const loadRunTimeBudgetCandidates$ = command(
  async (
    { get },
    startedBefore: Date,
    signal: AbortSignal,
  ): Promise<readonly RunTimeBudgetCandidate[]> => {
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

/**
 * Insert the steer once per run. The event id is derived from the run id, so a
 * later scan of the same run conflicts on it instead of steering twice.
 */
const persistRunTimeBudgetInput$ = command(
  async (
    { set },
    args: {
      readonly candidate: RunTimeBudgetCandidate;
      readonly startedBefore: Date;
      readonly createdAt: Date;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = set(writeDb$);

    // Keep the existing run lock and running recheck inside the append's input.
    // A terminal winner excludes the input before any sequence is reserved.
    const eligibleRun = exists(
      new QueryBuilder()
        .select({ id: activeAgentRuns.runId })
        .from(activeAgentRuns)
        .innerJoin(
          chatThreads,
          eq(chatThreads.id, activeAgentRuns.chatThreadId),
        )
        .where(
          and(
            eq(activeAgentRuns.runId, args.candidate.runId),
            eq(activeAgentRuns.status, "running"),
            eq(activeAgentRuns.chatThreadId, args.candidate.chatThreadId),
            lte(activeAgentRuns.startedAt, args.startedBefore),
            isNotNull(activeAgentRuns.triggerSource),
          ),
        )
        .for("update", { of: activeAgentRuns })
        .limit(1),
    );
    const event: PreparedChatEventRow = {
      id: runTimeBudgetEventIdForRun(args.candidate.runId),
      chatThreadId: args.candidate.chatThreadId,
      eventType: "input.budget",
      runId: null,
      payload: {
        userMessage: createUserMessageDocument({
          text: RUN_TIME_BUDGET_MESSAGE,
        }),
      },
      contextType: "agent_run",
      contextId: args.candidate.runId,
      createdAt: args.createdAt,
    };
    const inserted = parseRawRows(
      chatEventCommandResultSchema,
      await db.execute(
        appendCanonicalChatEventsSql([event], "id", eligibleRun),
      ),
    );
    signal.throwIfAborted();
    return inserted.length !== 0;
  },
);

/** The authenticated Run heartbeat and scheduled sweep share one append path. */
export const steerRunNearTimeBudget$ = command(
  async ({ set }, candidate: RunTimeBudgetCandidate, signal: AbortSignal) => {
    const createdAt = nowDate();
    const inserted = await set(
      persistRunTimeBudgetInput$,
      {
        candidate,
        startedBefore: new Date(
          createdAt.getTime() - RUN_TIME_BUDGET_STEER_AT_MS,
        ),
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
