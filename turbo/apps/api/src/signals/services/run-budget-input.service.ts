import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { usagePackCreditGrants } from "@okouai/db/schema/usage-pack-credit-grant";
import { creditExpiresRecord } from "@okouai/db/schema/credit-expires-record";
import { command } from "ccstate";
import {
  and,
  eq,
  exists,
  inArray,
  isNotNull,
  lte,
  notExists,
  sql,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { runTimeBudgetEventIdForRun } from "./assistant-event-id";
import {
  requireRunnerControl,
  type RunnerControlRun,
} from "../external/runner-control";
import {
  appendCanonicalChatEventsSql,
  chatEventCommandResultSchema,
  type PreparedChatEventRow,
} from "./chat-event-append.service";
import { createUserMessageDocument } from "./chat-user-message.service";
import { executionCreditQueries } from "./execution-credit-balance.service";

const RUN_TIME_BUDGET_MESSAGE = `This runner has a hard maximum runtime of 2 hours. The current run has been active for 115 minutes, leaving approximately 5 minutes before it is terminated.

A normal completion provides a reliable handoff for the next run. The handoff includes completed work, current state, verification performed, remaining work, and blockers.

Use the remaining time to leave the task in a resumable state and finish this turn normally.`;

const RUN_CREDIT_BUDGET_MESSAGE = `Available credits are running low. Wrap up this run now. Do not expand the scope or start expensive operations. Deliver the most useful result you have, briefly identify unfinished work, and finish this turn normally.`;

export interface RunBudgetCandidate {
  readonly runId: string;
  readonly chatThreadId: string;
}

/**
 * Insert the steer once per run. The event id is derived from the run id, so a
 * later scan of the same run conflicts on it instead of steering twice.
 */
export const persistRunBudgetInput$ = command(
  async (
    { set },
    args: {
      readonly candidate: RunBudgetCandidate;
      readonly budget:
        | { readonly kind: "time"; readonly startedBefore: Date }
        | { readonly kind: "credits" };
      readonly createdAt: Date;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    return await set(
      persistRunReminder$,
      {
        candidate: args.candidate,
        eventId: runTimeBudgetEventIdForRun(args.candidate.runId),
        message:
          args.budget.kind === "time"
            ? RUN_TIME_BUDGET_MESSAGE
            : RUN_CREDIT_BUDGET_MESSAGE,
        createdAt: args.createdAt,
        startedBefore:
          args.budget.kind === "time" ? args.budget.startedBefore : undefined,
      },
      signal,
    );
  },
);

// input.budget is the existing wire type for a server-authored whisper scoped
// to one Run. Unlike a queued prompt it can never launch a successor Run.
export const persistRunReminder$ = command(
  async (
    { set },
    args: {
      readonly candidate: RunBudgetCandidate;
      readonly eventId: string;
      readonly message: string;
      readonly createdAt: Date;
      readonly startedBefore?: Date;
      readonly includePending?: boolean;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = set(writeDb$);
    const { eventId } = args;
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
            args.includePending
              ? inArray(activeAgentRuns.status, ["pending", "running"])
              : eq(activeAgentRuns.status, "running"),
            eq(activeAgentRuns.chatThreadId, args.candidate.chatThreadId),
            args.startedBefore
              ? lte(activeAgentRuns.startedAt, args.startedBefore)
              : undefined,
            isNotNull(activeAgentRuns.triggerSource),
            // Avoid reserving another sequence number on subsequent charges.
            notExists(
              new QueryBuilder()
                .select({ id: chatEvents.id })
                .from(chatEvents)
                .where(eq(chatEvents.id, eventId)),
            ),
          ),
        )
        .for("update", { of: activeAgentRuns })
        .limit(1),
    );
    const event: PreparedChatEventRow = {
      id: eventId,
      chatThreadId: args.candidate.chatThreadId,
      eventType: "input.budget",
      runId: null,
      payload: {
        userMessage: createUserMessageDocument({ text: args.message }),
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

// A single post-commit read covers the charged runs, including pack-only debits.
// Share the time warning's event identity so only the first budget can steer.
export const steerRunsLowOnCredits$ = command(
  async (
    { set },
    args: { readonly orgId: string; readonly runIds: readonly string[] },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const createdAt = nowDate();
    const { expired, pack } = executionCreditQueries(
      activeAgentRuns,
      createdAt,
    );
    const expiry = db
      .select(expired.fields)
      .from(creditExpiresRecord)
      .where(expired.where);
    const grants = db
      .select(pack.fields)
      .from(usagePackCreditGrants)
      .where(pack.where);
    const available = sql`greatest(0, ${orgMetadata.credits} - coalesce((${expiry}), 0))
        + coalesce((${grants}), 0)`;
    const candidates = await db
      .select({
        runId: activeAgentRuns.runId,
        hostname: activeAgentRuns.runnerHostname,
        runnerId: activeAgentRuns.runnerId,
        heartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
        chatThreadId: chatThreads.id,
        runnerGroup: activeAgentRuns.runnerGroup,
      })
      .from(activeAgentRuns)
      .innerJoin(chatThreads, eq(chatThreads.id, activeAgentRuns.chatThreadId))
      .innerJoin(orgMetadata, eq(orgMetadata.orgId, activeAgentRuns.orgId))
      .where(
        and(
          eq(activeAgentRuns.orgId, args.orgId),
          inArray(activeAgentRuns.runId, [...args.runIds]),
          eq(activeAgentRuns.status, "running"),
          sql`${activeAgentRuns.launchSnapshot} ? 'creditSteerThreshold'`,
          sql`${available} between 1 and (${activeAgentRuns.launchSnapshot}->>'creditSteerThreshold')::integer`,
        ),
      );
    signal.throwIfAborted();
    const insertedRuns: RunnerControlRun[] = [];
    for (const candidate of candidates) {
      const inserted = await set(
        persistRunBudgetInput$,
        {
          candidate,
          createdAt,
          budget: { kind: "credits" },
        },
        signal,
      );
      signal.throwIfAborted();
      if (inserted && candidate.runnerGroup) {
        insertedRuns.push(candidate);
      }
    }
    if (insertedRuns.length > 0) {
      await requireRunnerControl(
        insertedRuns,
        { path: "runs/active-input" },
        signal,
      );
    }
  },
);
