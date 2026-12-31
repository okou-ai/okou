import type {
  ApprovalPresentation,
  ChatAction,
  ChatActionDecision,
  ChatActionDialog,
} from "@okouai/api-contracts/contracts/chat-actions";

import type { DriveProgress } from "@okouai/api-contracts/validators/chat-actions";

export type ActionArguments = ChatAction["arguments"];
export type ActionPresentation = ApprovalPresentation;
export type ActionDialog = ChatActionDialog;
export type ActionResult =
  ChatActionDecision | { receipt: string } | { drive: DriveProgress };
