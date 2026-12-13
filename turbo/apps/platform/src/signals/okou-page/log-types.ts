// API response types (matching app API contracts)
import type {
  LogStatus,
  TriggerSource,
} from "@okouai/api-contracts/contracts/logs";
import type { ActivityDetail } from "@okouai/api-contracts/validators/logs";
import type { RunEvent } from "@okouai/api-contracts/contracts/runs";
import { i18n } from "../../i18n/index.ts";

// Re-export from core contract to stay in sync with the API schema
export type { LogStatus, TriggerSource };

/** Inspect shows the source recorded in the exported log. */
export function getTriggerSourceLabel(source: TriggerSource): string {
  if (source === "proactive") {
    return i18n.t(($) => {
      return $.settings.dialog.sections.proactiveLearning.title;
    });
  }
  if (source === "automation-schedule") {
    return i18n.t(($) => {
      return $.activity.sources.automationSchedule;
    });
  }
  if (source === "automation-event") {
    return i18n.t(($) => {
      return $.activity.sources.automationEvent;
    });
  }
  return i18n.t(($) => {
    return $.activity.sources[source];
  });
}

// Detail response - full log information
export type LogDetail = ActivityDetail;

export type AgentEvent = RunEvent;
