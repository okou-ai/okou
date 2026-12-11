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
import { db$, writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";
import { advanceTimeAutomationAfterCompletion } from "./time-automation";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import { prepareAutomationDisabledFeedEvent$ } from "./automation-disabled-feed-event.service";
import {
  automationDisabledFeedEventInsertSql,
  automationDisableTransitionColumns,
} from "./automation-disabled-feed-event-sql";
import { settleMorningBriefScheduleForRun$ } from "./legacy-morning-brief-settlement.service";

const MAX_CONSECUTIVE_FAILURES = 3;
interface MorningBriefCallbackLineage {
  readonly orgId: string;
  readonly userId: string;
  readonly workflowId: string;
  readonly automationId: string;
}

export type TerminalRunSettlementResult =
  | { readonly success: true; readonly skipped?: true }
  | { readonly success: false; readonly error: string };

interface TerminalRunSettlementEnvelope {
  readonly runId: string;
  readonly status: "completed" | "failed";
  readonly failureReason?: RunFailureReasonToken | null;
}

interface MorningBriefCallbackLineageCandidate {
  readonly orgId: string;
  readonly ownerUserId: string | null;
  readonly workflowId: string;
  readonly officialBlueprintKey: string | null;
}

function morningBriefCallbackLineage(
  automationId: string,
  candidate: MorningBriefCallbackLineageCandidate | undefined,
): MorningBriefCallbackLineage | undefined {
  return candidate?.officialBlueprintKey ===
    MORNING_BRIEF_OFFICIAL_BLUEPRINT_KEY && candidate.ownerUserId !== null
    ? {
        orgId: candidate.orgId,
        userId: candidate.ownerUserId,
        workflowId: candidate.workflowId,
        automationId,
      }
    : undefined;
}

function sameMorningBriefCallbackLineage(
  left: MorningBriefCallbackLineage,
  right: MorningBriefCallbackLineage,
): boolean {
  return (
    left.orgId === right.orgId &&
    left.userId === right.userId &&
    left.workflowId === right.workflowId &&
    left.automationId === right.automationId
  );
}

type UnjournaledCallbackSettlementAttempt =
  | {
      readonly kind: "settled";
      readonly result: TerminalRunSettlementResult;
    }
  | {
      readonly kind: "retry-selected";
      readonly lineage: MorningBriefCallbackLineage;
    };

type UnjournaledRecurringAutomation =
  typeof workflowAutomations.$inferSelect & {
    readonly scheduleType: "cron" | "loop";
  };

type UnjournaledCallbackLineageRevalidation =
  | UnjournaledCallbackSettlementAttempt
  | {
      readonly kind: "continue";
      readonly automation: UnjournaledRecurringAutomation;
    };

function isUnjournaledRecurringAutomation(
  automation: typeof workflowAutomations.$inferSelect | undefined,
): automation is UnjournaledRecurringAutomation {
  return (
    automation !== undefined &&
    automation.enabled &&
    (automation.scheduleType === "cron" || automation.scheduleType === "loop")
  );
}

function skippedUnjournaledCallbackSettlement(): UnjournaledCallbackSettlementAttempt {
  return {
    kind: "settled",
    result: { success: true, skipped: true },
  };
}

function revalidateUnjournaledCallbackLineage(args: {
  readonly automationId: string;
  readonly lineage: MorningBriefCallbackLineage | undefined;
  readonly automation: typeof workflowAutomations.$inferSelect | undefined;
}): UnjournaledCallbackLineageRevalidation {
  const lockedLineage = morningBriefCallbackLineage(
    args.automationId,
    args.automation,
  );
  if (args.lineage === undefined && lockedLineage !== undefined) {
    // The optimistic ordinary/absent read became a Morning Brief row before
    // this read. Retry from Official identity;
    // never publish a successor on a stale identity.
    return { kind: "retry-selected", lineage: lockedLineage };
  }
  if (
    args.lineage !== undefined &&
    (lockedLineage === undefined ||
      !sameMorningBriefCallbackLineage(args.lineage, lockedLineage))
  ) {
    return skippedUnjournaledCallbackSettlement();
  }
  if (!isUnjournaledRecurringAutomation(args.automation)) {
    return skippedUnjournaledCallbackSettlement();
  }
  if (args.lineage !== undefined && args.automation.nextRunAt !== null) {
    // A pre-journal Morning Brief callback owns only the empty slot. A
    // toggle or a writer that already published a successor wins unchanged.
    return skippedUnjournaledCallbackSettlement();
  }
  return { kind: "continue", automation: args.automation };
}

interface WorkflowCallbackSettlementInput {
  readonly automationId: string;
  readonly callback: TerminalRunSettlementEnvelope;
  readonly lineage: MorningBriefCallbackLineage | undefined;
}

/** Settle pre-journal callbacks under the Official empty-slot fence; ordinary recurrences retain their existing contract. */
const attemptUnjournaledWorkflowAutomationCallbackSettlement$ = command(
  async (
    { set },
    args: WorkflowCallbackSettlementInput,
    signal?: AbortSignal,
  ): Promise<UnjournaledCallbackSettlementAttempt> => {
    const db = set(writeDb$);
    const [snapshot] = await db
      .select(workflowAutomationColumns())
      .from(workflowAutomations)
      .where(eq(workflowAutomations.id, args.automationId))
      .limit(1);
    signal?.throwIfAborted();
    const revalidation = revalidateUnjournaledCallbackLineage({
      automationId: args.automationId,
      lineage: args.lineage,
      automation: snapshot,
    });
    if (revalidation.kind !== "continue") {
      return revalidation;
    }
    const automation = revalidation.automation;
    const completedAt = nowDate();
    let isCreditError = false;
    if (args.callback.status === "failed") {
      if (args.callback.failureReason !== undefined) {
        isCreditError = args.callback.failureReason === "insufficient_credits";
      } else {
        const [terminal] = await db
          .select({ failureReason: chatEvents.failureReason })
          .from(chatEvents)
          .where(
            and(
              eq(chatEvents.runId, args.callback.runId),
              eq(chatEvents.orgId, automation.orgId),
              chatEventTerminalPredicate(chatEvents.eventType),
            ),
          )
          .limit(1);
        signal?.throwIfAborted();
        isCreditError = terminal?.failureReason === "insufficient_credits";
      }
    }
    const nextRunAt = advanceTimeAutomationAfterCompletion({
      scheduleType: automation.scheduleType,
      cronExpression: automation.cronExpression,
      intervalSeconds: automation.intervalSeconds,
      timezone: automation.timezone,
      completedAt,
      shouldDisable: false,
    });
    const advance: InFlightScheduleAdvance = {
      automationId: args.automationId,
      read: automation,
      automationValues: {
        consecutiveFailures: 0,
        nextRunAt,
        updatedAt: completedAt,
      },
      ordinaryFailure: {
        reset: args.callback.status === "completed",
        increment: args.callback.status === "failed" && !isCreditError ? 1 : 0,
        disableAt: MAX_CONSECUTIVE_FAILURES,
      },
      at: completedAt,
      // A Morning Brief compatibility callback owns only the empty slot; an
      // ordinary recurrence keeps its pre-existing enabled-only predicate.
      requireEmptySlot: args.lineage !== undefined,
      requireUnjournaledSlot: args.lineage !== undefined,
    };
    // Schedule edits publish their own next occurrence. A callback prepared
    // from an older recurrence must leave that publication and failure count
    // unchanged instead of correcting the new schedule after writing it.
    signal?.throwIfAborted();
    const feedEvent =
      args.callback.status === "failed" && !isCreditError
        ? await set(
            prepareAutomationDisabledFeedEvent$,
            automation,
            completedAt,
            signal,
          )
        : null;
    const transition = db.$with("automation_disable_transition").as(
      db
        .update(workflowAutomations)
        .set(inFlightScheduleAdvanceValues(advance))
        .where(
          and(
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
        )
        .returning(automationDisableTransitionColumns()),
    );
    const notice = db
      .$with("automation_disable_feed_event", {})
      .as(
        automationDisabledFeedEventInsertSql(
          feedEvent,
          sql.identifier("automation_disable_transition"),
        ),
      );
    const [committed] = await db
      .with(transition, notice)
      .select({ id: transition.id, enabled: transition.enabled })
      .from(transition);
    signal?.throwIfAborted();
    if (committed && !committed.enabled && feedEvent) {
      await publishAgentSuggestionsChangedSafely(feedEvent);
    }
    return committed !== undefined
      ? { kind: "settled", result: { success: true } }
      : skippedUnjournaledCallbackSettlement();
  },
);

const settleUnjournaledWorkflowAutomationCallback$ = command(
  async (
    { set },
    args: WorkflowCallbackSettlementInput,
    signal?: AbortSignal,
  ): Promise<TerminalRunSettlementResult> => {
    const first = await set(
      attemptUnjournaledWorkflowAutomationCallbackSettlement$,
      args,
      signal,
    );
    if (first.kind === "settled") {
      return first.result;
    }
    const retried = await set(
      attemptUnjournaledWorkflowAutomationCallbackSettlement$,
      { ...args, lineage: first.lineage },
      signal,
    );
    return retried.kind === "settled"
      ? retried.result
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
    const [fromEvent] = await db
      .select({ automationId: chatAutomationContext.automationId })
      .from(chatEvents)
      .innerJoin(
        chatAutomationContext,
        eq(chatAutomationContext.id, chatEvents.contextId),
      )
      .where(
        and(eq(chatEvents.id, runId), eq(chatEvents.contextType, "automation")),
      )
      .limit(1);
    signal.throwIfAborted();
    if (fromEvent) {
      return fromEvent.automationId;
    }
    // Deleted-thread fallback: recover schedule ownership from persisted schedule tables.
    const [fromMorningBrief] = await db
      .select({ automationId: morningBriefScheduleClaims.automationId })
      .from(morningBriefScheduleClaims)
      .where(eq(morningBriefScheduleClaims.runId, runId))
      .limit(1);
    signal.throwIfAborted();
    if (fromMorningBrief) {
      return fromMorningBrief.automationId;
    }
    const [fromAutomation] = await db
      .select({ id: workflowAutomations.id })
      .from(workflowAutomations)
      .where(
        and(
          eq(workflowAutomations.lastRunId, runId),
          eq(workflowAutomations.kind, "schedule"),
          inArray(workflowAutomations.scheduleType, ["cron", "loop"]),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return fromAutomation?.id ?? null;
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
    const db = set(writeDb$);
    const [candidate] = await db
      .select({
        kind: workflowAutomations.kind,
        scheduleType: workflowAutomations.scheduleType,
        orgId: workflowAutomations.orgId,
        ownerUserId: workflowAutomations.ownerUserId,
        workflowId: workflowAutomations.workflowId,
        officialBlueprintKey: workflowAutomations.officialBlueprintKey,
      })
      .from(workflowAutomations)
      .where(eq(workflowAutomations.id, automationId))
      .limit(1);
    signal.throwIfAborted();
    if (
      !candidate ||
      candidate.kind !== "schedule" ||
      (candidate.scheduleType !== "cron" && candidate.scheduleType !== "loop")
    ) {
      return { success: true, skipped: true };
    }
    return await set(
      settleUnjournaledWorkflowAutomationCallback$,
      {
        automationId,
        callback: input,
        lineage: morningBriefCallbackLineage(automationId, candidate),
      },
      signal,
    );
  },
);
