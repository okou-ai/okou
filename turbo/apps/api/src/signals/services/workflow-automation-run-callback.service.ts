import { publishAgentSuggestionsChangedSafely$ } from "../external/realtime";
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
import { and, eq, inArray, isNull, sql } from "drizzle-orm";
import {
  nullableDriverValueDecoder,
  pgIntegerDecoder,
} from "../../lib/db-structured-result";
import { db$, writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";
import { advanceTimeAutomationAfterCompletion } from "./time-automation";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import {
  commitAutomationDisableTransition$,
  prepareAutomationDisabledFeedEvent$,
} from "./automation-disabled-feed-event.service";
import { settleMorningBriefScheduleForRun$ } from "./legacy-morning-brief-settlement.service";
import {
  manualRecurrenceCondition,
  type AutomationRow,
} from "./workflow-automation-enqueue.service";

const MAX_CONSECUTIVE_FAILURES = 3;

export type TerminalRunSettlementResult =
  | { readonly success: true; readonly skipped?: true }
  | { readonly success: false; readonly error: string };

interface TerminalRunSettlementEnvelope {
  readonly runId: string;
  readonly status: "completed" | "failed" | "cancelled";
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

/** A skipped occurrence or credit failure preserves the existing failure count. */
export const advanceRecurringWorkflowSchedule$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly scheduleEventId: string | null;
      readonly manualRunId?: string;
      readonly outcome: "completed" | "failed" | "skipped";
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const { automation, scheduleEventId, outcome } = args;
    if (
      !automation.enabled ||
      automation.kind !== "schedule" ||
      (automation.scheduleType !== "cron" &&
        automation.scheduleType !== "loop") ||
      (automation.pendingScheduleEventId !== null &&
        automation.pendingScheduleEventId !== scheduleEventId)
    ) {
      return false;
    }
    const isMorningBrief =
      automation.officialBlueprintKey === MORNING_BRIEF_OFFICIAL_BLUEPRINT_KEY;
    // A manual Run can advance an idle schedule, but cannot consume a queued
    // occurrence. An edit or a prior settlement wins over a scheduled Run.
    const requireEmptySlot = isMorningBrief || !args.manualRunId;
    if (requireEmptySlot && automation.nextRunAt !== null) {
      return false;
    }
    const completedAt = nowDate();
    const isOrdinaryFailure = outcome === "failed";
    const scheduleType = automation.scheduleType;
    const nextRunAt = advanceTimeAutomationAfterCompletion({
      scheduleType,
      cronExpression: automation.cronExpression,
      intervalSeconds: automation.intervalSeconds,
      timezone: automation.timezone,
      completedAt,
    });
    const advance: InFlightScheduleAdvance = {
      automationId: automation.id,
      read: { ...automation, scheduleType },
      automationValues: {
        consecutiveFailures: 0,
        nextRunAt,
        updatedAt: completedAt,
      },
      ordinaryFailure: {
        reset: outcome === "completed",
        increment: isOrdinaryFailure ? 1 : 0,
        disableAt: MAX_CONSECUTIVE_FAILURES,
      },
      at: completedAt,
      requireEmptySlot,
      requireUnjournaledSlot: isMorningBrief,
    };
    // Check the observed queue ID again in the UPDATE. A newer occurrence
    // can own the same empty slot with exactly the same schedule settings.
    signal.throwIfAborted();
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
        values: {
          ...inFlightScheduleAdvanceValues(advance),
          // Keep inputs queued by an older API until all pre-upgrade slots settle.
          ...(scheduleType === "loop" && automation.pendingScheduleEventId
            ? { lastLoopInputId: automation.pendingScheduleEventId }
            : {}),
          pendingScheduleEventId: null,
        },
        where: and(
          inFlightScheduleAdvanceCondition(advance),
          args.manualRunId
            ? manualRecurrenceCondition(
                automation,
                scheduleEventId,
                args.manualRunId,
              )
            : undefined,
          automation.pendingScheduleEventId === null
            ? isNull(workflowAutomations.pendingScheduleEventId)
            : eq(
                workflowAutomations.pendingScheduleEventId,
                automation.pendingScheduleEventId,
              ),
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
      await set(publishAgentSuggestionsChangedSafely$, feedEvent);
    }
    return committed !== null;
  },
);

const loadScheduledAutomationForRun$ = command(
  async ({ get }, runId: string, signal: AbortSignal) => {
    const db = get(db$);
    // Prefer event-linked context; fall back to persisted schedule tables for deleted threads.
    const [match] = await db
      .select({
        automationId: chatAutomationContext.automationId,
        scheduleEventId: chatEvents.revokesEventId,
        eventType: chatAutomationContext.eventType,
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
            scheduleEventId: morningBriefScheduleClaims.queueEventId,
            eventType: sql`NULL::text`.mapWith(
              nullableDriverValueDecoder(chatAutomationContext.eventType),
            ),
            priority: sql`1`.mapWith(pgIntegerDecoder).as("priority"),
          })
          .from(morningBriefScheduleClaims)
          .where(eq(morningBriefScheduleClaims.runId, runId)),
      )
      .unionAll(
        db
          .select({
            automationId: workflowAutomations.id,
            scheduleEventId: sql`NULL::uuid`.mapWith(
              nullableDriverValueDecoder(chatEvents.revokesEventId),
            ),
            eventType: sql`NULL::text`.mapWith(
              nullableDriverValueDecoder(chatAutomationContext.eventType),
            ),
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
    return match;
  },
);

/** Complete the exact journaled occurrence, or preserve the ordinary recurrence contract. */
export const settleWorkflowAutomationRun$ = command(
  async (
    { set },
    input: TerminalRunSettlementEnvelope,
    signal: AbortSignal,
  ): Promise<TerminalRunSettlementResult> => {
    const match = await set(
      loadScheduledAutomationForRun$,
      input.runId,
      signal,
    );
    signal.throwIfAborted();
    if (!match) {
      return { success: true, skipped: true };
    }
    const { automationId, scheduleEventId } = match;
    const settlement = input.status === "completed" ? "completed" : "failed";
    const settled = await set(
      settleMorningBriefScheduleForRun$,
      {
        automationId,
        runId: input.runId,
        settlement,
      },
      signal,
    );
    if (settled) {
      return { success: true };
    }
    const [automation] = await set(writeDb$)
      .select(workflowAutomationColumns())
      .from(workflowAutomations)
      .where(eq(workflowAutomations.id, automationId))
      .limit(1);
    signal.throwIfAborted();
    if (!automation) {
      return { success: true, skipped: true };
    }
    const manual = match.eventType === "manual";
    const cancelled =
      input.status === "cancelled" && automation.officialBlueprintKey === null;
    // A stopped manual Run owns no scheduled occurrence to advance.
    if (cancelled && manual) {
      return { success: true, skipped: true };
    }
    const creditFailure = await set(
      isCreditFailure$,
      { callback: input, orgId: automation.orgId },
      signal,
    );
    const skipped =
      creditFailure || (cancelled && match.eventType === "schedule");
    const advanced = await set(
      advanceRecurringWorkflowSchedule$,
      {
        automation,
        scheduleEventId,
        manualRunId: manual ? input.runId : undefined,
        outcome: skipped ? "skipped" : settlement,
      },
      signal,
    );
    return advanced ? { success: true } : { success: true, skipped: true };
  },
);
