import type {
  ApprovalPresentation,
  ChatAction,
  ChatActionDecision,
  ChatActionDialog,
} from "@okouai/api-contracts/contracts/chat-actions";

export type ActionArguments = ChatAction["arguments"];
export type ActionPresentation = ApprovalPresentation;
export type ActionDialog = ChatActionDialog;
export type ActionResult = ChatActionDecision | { receipt: string };
