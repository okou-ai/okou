import { command } from "ccstate";
import { nowDate } from "../../lib/time";
import { loadRunAutonomyBudget$ } from "./autonomy-budget.service";
import {
  loadAutomationOwnerTimezone$,
  loadAutomationWorkflowRunTarget$,
  loadOwnedAutomation$,
  type AutomationActionInput,
  type WorkflowAutomationRunNowResult,
} from "./workflow-automation.service";
import { buildWorkflowScheduleAutomationBrief } from "./workflow-automation-brief.service";
import type { WorkflowAutomationContext } from "./workflow-automation-context.service";
import {
  manualRunSchedule,
  type AutomationRow,
} from "./workflow-automation-enqueue.service";
import { runWorkflowAutomationNow$ } from "./workflow-automation-run.service";
import { workflowAutomationTriggerSource } from "./workflow-automation-trigger-source";
import { ensureWorkflowUserAutomationThread$ } from "./workflow-user-automation-thread.service";
import { RETIRED_WORKFLOW_RUN_MESSAGE } from "./official-workflow-constants";

/**
 * Repeated "Run now" clicks are otherwise indistinguishable, so the request time
 * is this run's unique identifier.
 */
function manualTriggerContext(args: {
  readonly automation: AutomationRow;
  readonly workflowName: string;
  readonly requestedAt: Date;
  readonly sourceRunId?: string;
}): WorkflowAutomationContext {
  const requestedAt = args.requestedAt.toISOString();
  return {
    workflowName: args.workflowName,
    eventType: "manual",
    event: {
      automationId: args.automation.id,
      trigger: "manual",
      requestedAt,
      ...(args.automation.kind === "schedule"
        ? { schedule: manualRunSchedule(args.automation) }
        : {}),
      ...(args.sourceRunId === undefined
        ? {}
        : { sourceRunId: args.sourceRunId }),
    },
  };
}

export const runOwnedWorkflowAutomationNow$ = command(
  async (
    { set },
    args: AutomationActionInput,
    signal: AbortSignal,
  ): Promise<WorkflowAutomationRunNowResult> => {
    const owned = await set(loadOwnedAutomation$, args, signal);
    signal.throwIfAborted();
    if ("kind" in owned) {
      return owned;
    }
    const { automation } = owned;
    const target = await set(
      loadAutomationWorkflowRunTarget$,
      {
        orgId: args.orgId,
        workflowId: automation.workflowId,
        member: args.member,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!target) {
      return { kind: "not-found" };
    }
    if (
      automation.officialBlueprintKey !== null ||
      owned.officialDefinitionName !== null
    ) {
      return {
        kind: "conflict",
        message: RETIRED_WORKFLOW_RUN_MESSAGE,
      };
    }
    const currentTime = nowDate();
    const ownerTimezone = await set(
      loadAutomationOwnerTimezone$,
      automation,
      signal,
    );
    signal.throwIfAborted();
    const chatThreadId = await set(
      ensureWorkflowUserAutomationThread$,
      {
        orgId: automation.orgId,
        userId: automation.ownerUserId,
        workflowId: automation.workflowId,
        workflowTitle: target.workflowTitle,
        currentTime,
      },
      signal,
    );
    signal.throwIfAborted();
    if (typeof chatThreadId !== "string") {
      return chatThreadId;
    }

    const sourceAutonomyBudget =
      args.sourceRunId === undefined
        ? null
        : await set(loadRunAutonomyBudget$, args.sourceRunId, signal);
    signal.throwIfAborted();

    const manualContext = manualTriggerContext({
      automation,
      workflowName: target.workflowName,
      requestedAt: currentTime,
      ...(args.sourceRunId === undefined
        ? {}
        : { sourceRunId: args.sourceRunId }),
    });
    await set(
      runWorkflowAutomationNow$,
      {
        automation,
        chatThreadId,
        automationContext: manualContext,
        apiStartTime: currentTime.getTime(),
        ...(sourceAutonomyBudget === null ? {} : { sourceAutonomyBudget }),
        triggerSource: workflowAutomationTriggerSource(automation),
        triggerBrief:
          buildWorkflowScheduleAutomationBrief({
            createdAt: currentTime,
            scheduleType: automation.scheduleType,
            cronExpression: automation.cronExpression,
            intervalSeconds: automation.intervalSeconds,
            atTime: automation.atTime,
            automationTimezone: automation.timezone,
            userTimezone: ownerTimezone,
          }) ?? undefined,
        replacePendingScheduleTick: false,
      },
      signal,
    );
    signal.throwIfAborted();
    return { kind: "enqueued", chatThreadId };
  },
);
