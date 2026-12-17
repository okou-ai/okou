import type { OfficialWorkflowArchivedSnapshot as ApiOfficialWorkflowArchivedSnapshot } from "@okouai/api-contracts/contracts/official-workflow-catalog";
import type { WorkflowRecap as ApiWorkflowRecap } from "@okouai/api-contracts/validators/workflow-recap";
import type { JsonObject } from "./shared";
import type { WorkflowAttachments as ApiWorkflowAttachments } from "@okouai/api-contracts/contracts/workflow-attachments";
import type { OfficialWorkflowParameterBinding as ApiOfficialWorkflowParameterBinding } from "@okouai/api-contracts/contracts/official-workflow-bindings";

export type WorkflowRecap = ApiWorkflowRecap;
export type WorkflowAttachments = ApiWorkflowAttachments;
export type WorkflowAutomationEventConfig = JsonObject;
export type RecentWorkflowIds = string[];
export type OfficialWorkflowParameterBinding =
  ApiOfficialWorkflowParameterBinding;
export type OfficialWorkflowParameterBindings =
  OfficialWorkflowParameterBinding[];

export type OfficialWorkflowArchivedSnapshot =
  ApiOfficialWorkflowArchivedSnapshot;
