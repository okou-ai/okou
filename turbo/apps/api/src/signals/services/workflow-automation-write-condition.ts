import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { and, eq } from "drizzle-orm";
import { observedWorkflowAutomationCondition } from "./workflow-automation-snapshot";

type AutomationRow = typeof workflowAutomations.$inferSelect;

export function isUserSchedule(automation: AutomationRow) {
  return (
    automation.kind === "schedule" && automation.officialBlueprintKey === null
  );
}

export function workflowAutomationToggleCondition(
  automation: AutomationRow,
  enabled: boolean,
) {
  if (isUserSchedule(automation)) {
    return and(
      observedWorkflowAutomationCondition(automation),
      eq(workflowAutomations.enabled, !enabled),
    );
  }
  return automation.officialBlueprintKey === null
    ? eq(workflowAutomations.id, automation.id)
    : observedWorkflowAutomationCondition(automation);
}
