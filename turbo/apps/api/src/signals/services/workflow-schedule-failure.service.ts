import { publishAgentSuggestionsChangedSafely$ } from "../external/realtime";
import { MORNING_BRIEF_OFFICIAL_BLUEPRINT_KEY } from "../../lib/proactive-constants";
import { chatAutomationContext } from "@okouai/db/schema/chat-automation-context";
import { morningBriefScheduleClaims } from "@okouai/db/schema/morning-brief-schedule-claim";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";

import { pgTextDecoder } from "../../lib/db-structured-result";

import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { settle } from "../utils";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import {
  commitAutomationDisableTransition$,
  prepareAutomationDisabledFeedEvent$,
} from "./automation-disabled-feed-event.service";
import { settleMorningBriefSchedulePreRunFailure$ } from "./legacy-morning-brief-settlement.service";
import { calculateNextRun } from "./time-automation";
import { advanceRecurringWorkflowSchedule$ } from "./workflow-automation-run-callback.service";
import { scheduleFailurePauseValues } from "./workflow-schedule-failure-policy";
import {
  onceScheduleInputCondition,
  type AutomationRow,
  type WorkflowScheduleClaim,
} from "./workflow-automation-enqueue.service";
import { workflowAutomationSnapshotCondition } from "./workflow-automation-snapshot";

const log = logger("WorkflowScheduleFailure");

const MAX_CONSECUTIVE_FAILURES = 3;

/** A schedule tick that started no run, as its schedule accounting sees it. */
interface PreRunFailure {
  readonly message: string;
  readonly isCreditError: boolean;
}

/** A tick that threw before its queue input committed. */
export function preRunFailureFromError(error: unknown): PreRunFailure {
  return {
    message: error instanceof Error ? error.message : String(error),
    isCreditError: false,
  };
}

function advanceAfterPreRunFailure(
  automation: AutomationRow,
  failureTime: Date,
): Date | null {
  if (automation.scheduleType === "cron" && automation.cronExpression) {
    return calculateNextRun(
      automation.cronExpression,
      automation.timezone,
      failureTime,
    );
  }
  if (automation.scheduleType === "loop" && automation.intervalSeconds) {
    return new Date(failureTime.getTime() + automation.intervalSeconds * 1000);
  }
  return null;
}

/** A concurrent writer changed the selected Official automation. */
class StalePreRunFailure extends Error {}

const STALE_PRE_RUN_FAILURE = {
  disabled: false,
  consecutiveFailures: 0,
} as const;

function preRunFailureOutcome(
  counted: { readonly consecutiveFailures: number },
  failure: PreRunFailure,
) {
  return {
    disabled:
      !failure.isCreditError &&
      counted.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES,
    consecutiveFailures: counted.consecutiveFailures,
  };
}

interface PreRunFailureInput {
  readonly automation: AutomationRow;
  readonly failure: PreRunFailure;
  readonly stillDueAt?: Date;
  readonly scheduleClaim?: WorkflowScheduleClaim;
  readonly rejectedInputId?: string;
}

/** Count only the still-due Official row version; a winning concurrent writer remains authoritative. */
const recordSelectedMorningBriefPreRunFailure$ = command(
  async (
    { set },
    args: PreRunFailureInput,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const { automation, failure, stillDueAt } = args;
    if (
      automation.officialBlueprintKey !== MORNING_BRIEF_OFFICIAL_BLUEPRINT_KEY
    ) {
      return false;
    }
    const db = set(writeDb$);
    const settled = await settle(
      (async () => {
        const [current] = await db
          .select({
            ...workflowAutomationColumns(),
            rowVersion: sql`${workflowAutomations}.xmin::text`.mapWith(
              pgTextDecoder,
            ),
          })
          .from(workflowAutomations)
          .where(eq(workflowAutomations.id, automation.id))
          .limit(1);
        signal.throwIfAborted();
        if (
          !current ||
          (stillDueAt !== undefined &&
            current.nextRunAt?.getTime() !== stillDueAt.getTime()) ||
          (current.scheduleType !== "once" && !current.enabled)
        ) {
          return STALE_PRE_RUN_FAILURE;
        }
        const failureTime = nowDate();
        const shouldDisable =
          !failure.isCreditError &&
          current.consecutiveFailures + 1 >= MAX_CONSECUTIVE_FAILURES;
        const nextRunAt = advanceAfterPreRunFailure(current, failureTime);
        const feedEvent = shouldDisable
          ? await set(
              prepareAutomationDisabledFeedEvent$,
              current,
              failureTime,
              signal,
            )
          : null;
        const updated = await set(
          commitAutomationDisableTransition$,
          {
            values: {
              consecutiveFailures: sql`${workflowAutomations.consecutiveFailures} + ${failure.isCreditError ? 0 : 1}`,
              ...(shouldDisable ? { enabled: false } : {}),
              nextRunAt,
              updatedAt: failureTime,
            },
            where: and(
              eq(workflowAutomations.id, current.id),
              sql`${workflowAutomations}.xmin::text = ${current.rowVersion}`,
            ),
            feedEvent,
          },
          signal,
        );
        if (!updated) {
          throw new StalePreRunFailure();
        }
        if (feedEvent && shouldDisable) {
          await set(publishAgentSuggestionsChangedSafely$, feedEvent);
        }
        return preRunFailureOutcome(updated, failure);
      })(),
      signal,
    );
    signal.throwIfAborted();
    if (!settled.ok && !(settled.error instanceof StalePreRunFailure)) {
      throw settled.error;
    }
    const outcome = settled.ok ? settled.value : STALE_PRE_RUN_FAILURE;
    if (outcome.disabled) {
      log.warn(
        "Official Workflow paused after consecutive failures; recovery is scheduled",
        {
          automationId: automation.id,
          workflowId: automation.workflowId,
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          error: failure.message,
          consecutiveFailures: outcome.consecutiveFailures,
        },
      );
    }
    return true;
  },
);

/** Only a still-unconsumed anchor may publish a pre-claim failure successor. */
export const recordPreRunFailure$ = command(
  async (
    { set },
    args: PreRunFailureInput,
    signal: AbortSignal,
  ): Promise<void> => {
    const { automation, failure, stillDueAt, scheduleClaim } = args;
    if (await set(recordSelectedMorningBriefPreRunFailure$, args, signal)) {
      return;
    }
    const failureTime = nowDate();
    const increment = failure.isCreditError ? 0 : 1;
    const threshold = sql`${workflowAutomations.consecutiveFailures} + ${increment} >= ${MAX_CONSECUTIVE_FAILURES}`;
    const nextRunAt = advanceAfterPreRunFailure(automation, failureTime);
    const feedEvent = failure.isCreditError
      ? null
      : await set(
          prepareAutomationDisabledFeedEvent$,
          automation,
          failureTime,
          signal,
        );
    const updated = await set(
      commitAutomationDisableTransition$,
      {
        values: {
          consecutiveFailures: sql`${workflowAutomations.consecutiveFailures} + ${increment}`,
          ...(failure.isCreditError
            ? { nextRunAt }
            : scheduleFailurePauseValues(threshold, nextRunAt)),
          pendingScheduleEventId: args.rejectedInputId ? null : undefined,
          lastRunAt:
            automation.scheduleType === "loop" ||
            automation.scheduleType === "once"
              ? scheduleClaim?.claimedAt
              : undefined,
          updatedAt: failureTime,
        },
        where: and(
          eq(workflowAutomations.id, automation.id),
          eq(workflowAutomations.orgId, automation.orgId),
          eq(workflowAutomations.ownerUserId, automation.ownerUserId),
          eq(workflowAutomations.workflowId, automation.workflowId),
          sql`${workflowAutomations.scheduleType} IS NOT DISTINCT FROM ${automation.scheduleType}`,
          automation.scheduleType === "once"
            ? undefined
            : eq(workflowAutomations.enabled, true),
          args.rejectedInputId
            ? onceScheduleInputCondition(args.rejectedInputId)
            : undefined,
          stillDueAt
            ? eq(workflowAutomations.nextRunAt, stillDueAt)
            : undefined,
          workflowAutomationSnapshotCondition(
            scheduleClaim?.automationSnapshot,
          ),
        ),
        feedEvent,
      },
      signal,
    );
    if (
      !failure.isCreditError &&
      updated &&
      !updated.enabled &&
      updated.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES
    ) {
      if (feedEvent) {
        await set(publishAgentSuggestionsChangedSafely$, feedEvent);
      }
      log.debug(
        "Workflow automation auto-disabled after consecutive failures",
        {
          automationId: automation.id,
          workflowId: automation.workflowId,
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          error: failure.message,
          consecutiveFailures: updated.consecutiveFailures,
        },
      );
    }
  },
);

/** Resolve the exact rejected input before settling its own schedule occurrence. */
export const settleRejectedAutomationInput$ = command(
  async (
    { set },
    args: {
      readonly contextId: string | null;
      readonly queueEventId: string;
      readonly error: { readonly code: string; readonly message: string };
    },
    signal: AbortSignal,
  ): Promise<void> => {
    if (args.contextId === null) {
      return;
    }
    const [target] = await set(writeDb$)
      .select({
        automation: workflowAutomationColumns(),
        claimId: morningBriefScheduleClaims.id,
      })
      .from(chatAutomationContext)
      .innerJoin(
        workflowAutomations,
        eq(workflowAutomations.id, chatAutomationContext.automationId),
      )
      .leftJoin(
        morningBriefScheduleClaims,
        eq(morningBriefScheduleClaims.queueEventId, args.queueEventId),
      )
      .where(
        and(
          eq(chatAutomationContext.id, args.contextId),
          eq(chatAutomationContext.eventType, "schedule"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!target) {
      return;
    }
    const failure = {
      message: `${args.error.code}: ${args.error.message}`,
      isCreditError: args.error.code === "INSUFFICIENT_CREDITS",
    };
    if (target.claimId) {
      await set(
        settleMorningBriefSchedulePreRunFailure$,
        {
          automationId: target.automation.id,
          claimId: target.claimId,
          isCreditError: failure.isCreditError,
        },
        signal,
      );
    } else if (
      target.automation.officialBlueprintKey === null &&
      (target.automation.scheduleType === "cron" ||
        target.automation.scheduleType === "loop")
    ) {
      await set(
        advanceRecurringWorkflowSchedule$,
        {
          automation: target.automation,
          scheduleEventId: args.queueEventId,
          outcome: failure.isCreditError ? "skipped" : "failed",
        },
        signal,
      );
    } else {
      await set(
        recordPreRunFailure$,
        {
          automation: target.automation,
          failure,
          rejectedInputId:
            target.automation.scheduleType === "once"
              ? args.queueEventId
              : undefined,
        },
        signal,
      );
    }
  },
);
