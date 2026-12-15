import { publishAgentSuggestionsChangedSafely } from "../external/realtime";
import {
  inFlightScheduleAdvanceCondition,
  inFlightScheduleAdvanceValues,
  type InFlightScheduleAdvance,
} from "./workflow-schedule-settlement";
import { command } from "ccstate";
import type { RunFailureReasonToken } from "@okouai/api-contracts/contracts/run-failure-reasons";
import { MORNING_BRIEF_OFFICIAL_BLUEPRINT_KEY } from "../../lib/proactive-constants";
import { chatAutomationContext } from "@okouai/db/schema/chat-automation-context";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { morningBriefScheduleClaims } from "@okouai/db/schema/morning-brief-schedule-claim";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { and, eq, inArray, sql } from "drizzle-orm";
import { pgIntegerDecoder } from "../../lib/db-structured-result";
import { db$, writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";
import { advanceTimeAutomationAfterCompletion } from "./time-automation";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import {
  commitAutomationDisableTransition$,
  prepareAutomationDisabledFeedEvent$,
} from "./automation-disabled-feed-event.service";
import { settleMorningBriefScheduleForRun$ } from "./legacy-morning-brief-settlement.service";

const MAX_CONSECUTIVE_FAILURES = 3;

export type TerminalRunSettlementResult =
  | { readonly success: true; readonly skipped?: true }
  | { readonly success: false; readonly error: string };

interface TerminalRunSettlementEnvelope {
  readonly runId: string;
  readonly status: "completed" | "failed";
  readonly failureReason?: RunFailureReasonToken | null;
}

const isCreditFailure$ = command(
  async (
    { set },
    args: {
      readonly callback: TerminalRunSettlementEnvelope;
      readonly orgId: string;
    },
    signal?: AbortSignal,
  ): Promise<boolean> => {
    if (args.callback.status !== "failed") {
      return false;
    }
    if (args.callback.failureReason !== undefined) {
      return args.callback.failureReason === "insufficient_credits";
    }
    const [terminal] = await set(writeDb$)
      .select({ failureReason: chatEvents.failureReason })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.runId, args.callback.runId),
          eq(chatEvents.orgId, args.orgId),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      )
      .limit(1);
    signal?.throwIfAborted();
    return terminal?.failureReason === "insufficient_credits";
  },
);

/** Settle pre-journal callbacks under the Official empty-slot fence; ordinary recurrences retain their existing contract. */
const settleUnjournaledWorkflowAutomationCallback$ = command(
  async (
    { set },
    args: {
      readonly automationId: string;
      readonly callback: TerminalRunSettlementEnvelope;
    },
    signal?: AbortSignal,
  ): Promise<TerminalRunSettlementResult> => {
    const db = set(writeDb$);
    const [automation] = await db
      .select(workflowAutomationColumns())
      .from(workflowAutomations)
      .where(eq(workflowAutomations.id, args.automationId))
      .limit(1);
    signal?.throwIfAborted();
    if (
      !automation?.enabled ||
      automation.kind !== "schedule" ||
      (automation.scheduleType !== "cron" && automation.scheduleType !== "loop")
    ) {
      return { success: true, skipped: true };
    }
    const isMorningBrief =
      automation.officialBlueprintKey ===
        MORNING_BRIEF_OFFICIAL_BLUEPRINT_KEY && automation.ownerUserId !== null;
    if (isMorningBrief && automation.nextRunAt !== null) {
      // A pre-journal Morning Brief callback owns only the empty slot. A
      // toggle or a writer that already published a successor wins unchanged.
      return { success: true, skipped: true };
    }
    const completedAt = nowDate();
    const isOrdinaryFailure =
      args.callback.status === "failed" &&
      !(await set(
        isCreditFailure$,
        { callback: args.callback, orgId: automation.orgId },
        signal,
      ));
    const scheduleType = automation.scheduleType;
    const nextRunAt = advanceTimeAutomationAfterCompletion({
      scheduleType,
      cronExpression: automation.cronExpression,
      intervalSeconds: automation.intervalSeconds,
      timezone: automation.timezone,
      completedAt,
      shouldDisable: false,
    });
    const advance: InFlightScheduleAdvance = {
      automationId: args.automationId,
      read: { ...automation, scheduleType },
      automationValues: {
        consecutiveFailures: 0,
        nextRunAt,
        updatedAt: completedAt,
      },
      ordinaryFailure: {
        reset: args.callback.status === "completed",
        increment: isOrdinaryFailure ? 1 : 0,
        disableAt: MAX_CONSECUTIVE_FAILURES,
      },
      at: completedAt,
      // A Morning Brief compatibility callback owns only the empty slot; an
      // ordinary recurrence keeps its pre-existing enabled-only predicate.
      requireEmptySlot: isMorningBrief,
      requireUnjournaledSlot: isMorningBrief,
    };
    // Schedule edits publish their own next occurrence. A callback prepared
    // from an older recurrence must leave that publication and failure count
    // unchanged instead of correcting the new schedule after writing it.
    signal?.throwIfAborted();
    const feedEvent = isOrdinaryFailure
      ? await set(
          prepareAutomationDisabledFeedEvent$,
          automation,
          completedAt,
          signal,
        )
      : null;
    const committed = await set(
      commitAutomationDisableTransition$,
      {
        values: inFlightScheduleAdvanceValues(advance),
        where: and(
          inFlightScheduleAdvanceCondition(advance),
          eq(workflowAutomations.scheduleType, automation.scheduleType),
          sql`${workflowAutomations.cronExpression} IS NOT DISTINCT FROM ${automation.cronExpression}`,
          sql`${workflowAutomations.intervalSeconds} IS NOT DISTINCT FROM ${automation.intervalSeconds}`,
          eq(workflowAutomations.timezone, automation.timezone),
          eq(workflowAutomations.orgId, automation.orgId),
          eq(workflowAutomations.workflowId, automation.workflowId),
          sql`${workflowAutomations.ownerUserId} IS NOT DISTINCT FROM ${automation.ownerUserId}`,
          sql`${workflowAutomations.officialBlueprintKey} IS NOT DISTINCT FROM ${automation.officialBlueprintKey}`,
        ),
        feedEvent,
      },
      signal,
    );
    if (committed && !committed.enabled && feedEvent) {
      await publishAgentSuggestionsChangedSafely(feedEvent);
    }
    return committed !== null
      ? { success: true }
      : { success: true, skipped: true };
  },
);

const loadScheduledAutomationIdForRun$ = command(
  async (
    { get },
    runId: string,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = get(db$);
    // Prefer event-linked context; fall back to persisted schedule tables for deleted threads.
    const [match] = await db
      .select({
        automationId: chatAutomationContext.automationId,
        priority: sql`0`.mapWith(pgIntegerDecoder).as("priority"),
      })
      .from(chatEvents)
      .innerJoin(
        chatAutomationContext,
        eq(chatAutomationContext.id, chatEvents.contextId),
      )
      .where(
        and(eq(chatEvents.id, runId), eq(chatEvents.contextType, "automation")),
      )
      .unionAll(
        db
          .select({
            automationId: morningBriefScheduleClaims.automationId,
            priority: sql`1`.mapWith(pgIntegerDecoder).as("priority"),
          })
          .from(morningBriefScheduleClaims)
          .where(eq(morningBriefScheduleClaims.runId, runId)),
      )
      .unionAll(
        db
          .select({
            automationId: workflowAutomations.id,
            priority: sql`2`.mapWith(pgIntegerDecoder).as("priority"),
          })
          .from(workflowAutomations)
          .where(
            and(
              eq(workflowAutomations.lastRunId, runId),
              eq(workflowAutomations.kind, "schedule"),
              inArray(workflowAutomations.scheduleType, ["cron", "loop"]),
            ),
          ),
      )
      .orderBy(sql`"priority" ASC`)
      .limit(1);
    signal.throwIfAborted();
    return match?.automationId ?? null;
  },
);

/** Complete the exact journaled occurrence, or preserve the ordinary recurrence contract. */
export const settleWorkflowAutomationRun$ = command(
  async (
    { set },
    input: TerminalRunSettlementEnvelope,
    signal: AbortSignal,
  ): Promise<TerminalRunSettlementResult> => {
    const automationId = await set(
      loadScheduledAutomationIdForRun$,
      input.runId,
      signal,
    );
    signal.throwIfAborted();
    if (!automationId) {
      return { success: true, skipped: true };
    }
    const settled = await set(
      settleMorningBriefScheduleForRun$,
      {
        automationId,
        runId: input.runId,
        settlement: input.status === "completed" ? "completed" : "failed",
      },
      signal,
    );
    if (settled) {
      return { success: true };
    }
    return await set(
      settleUnjournaledWorkflowAutomationCallback$,
      { automationId, callback: input },
      signal,
    );
  },
);
