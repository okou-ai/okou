import type {
  ApprovalPresentation,
  ChatAction,
  ChatActionDecision,
  ChatActionDialog,
} from "@okouai/api-contracts/contracts/chat-actions";

// A Teams file request opens the normal channel page. Its receipt must also
// verify the exact connector and, on reconnect, the original member account.
export type ActionArguments =
  | ChatAction["arguments"]
  | {
      readonly channel: "teams";
      readonly teamsFiles: {
        readonly customConnectorId: string;
        readonly connectionId?: string;
      };
    };
export type ActionPresentation = ApprovalPresentation;
export type ActionDialog = ChatActionDialog;
export type ActionResult =
  | (ChatActionDecision & {
      offlineDeviceIds?: string[];
      retained?: string[];
      grantUntil?: string | null;
      existingAccount?: boolean;
      providerScope?: string;
      trigger?: { name: string; mailbox?: string | null };
    })
  | { receipt: string };
