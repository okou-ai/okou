import { InvalidArgumentError, Option } from "commander";
import {
  approvalPresentationSchema,
  type ChatAction,
} from "@okouai/api-contracts/contracts/chat-actions";

export const approvalGuidance = {
  "remote.access":
    "The user sees each device, its Control or Network capabilities and the reason. A shared reason appears once. Access spans chats for the chosen duration.",
  "connector.permission":
    "The review lists the grants by service. Each applies across chats and accounts for that service. A batch has one decision.",
  "connector.account":
    "Account access spans chats. Selecting this account for a run is a separate operation.",
  "connector.connect":
    "The sign-in page identifies the service. A confirmed connection can resume work.",
  "connector.authorize":
    "The confirmation page shows the verified account and requested scopes. Credentials stay with the provider.",
  "browser.authorize":
    "Cloud browsing covers this chat. Private values have a separate secure input form.",
  "channel.connect":
    "Opening settings leaves the request pending until the channel is connected.",
  "bank.access":
    "The review shows --reason. The user selects accounts and duration for read-only access and decides when to continue.",
  "mcp.elicitation":
    "The tool supplies the question and choices after the call. The task context can be supplied up front.",
  "email.review":
    "The review shows current drafts, recipients and attachments. Only the user sends. A batch can be partially sent.",
  "google.workspace":
    "Explain the requested Workspace task and its impact. Okou displays the exact account, operation and inputs for a single use.",
  "gmail.trigger":
    "The rule runs on future matches. Unfiltered new-message rules match every incoming message. The review URL occupies its own line in the originating reply.",
  "drive.upload":
    "Explain why the files are being saved together. Okou shows the destination, account and file list.",
  "gmail.attachment":
    "This is one-time access. The user sees the sender and filenames. Review requires the exact URL on its own line in the originating reply.",
  "subscription.reset":
    "The review shows credit cost, balance and usage windows. A reset spends one credit when redeemed.",
  "wallet.connect":
    "Connecting Link and approving a purchase are separate decisions.",
  "wallet.approval":
    "Link receives the purchase context. The chat shows the amount, currency and merchant. Purchase approval and payment settlement are separate events.",
} satisfies Record<ChatAction["actionType"], string>;

export function approvalOption(type: ChatAction["actionType"]) {
  return new Option(
    "--approval <json>",
    "Optional task context in the user's language. " +
      approvalGuidance[type] +
      " Okou supplies the verified scope and buttons. This text is visible in chat history. Credentials are private. The callback is a separate message for a later run. " +
      "Single-line JSON fields: title (64), optional description (160), details (3 strings of 120), groups (2 titles of 64, each with 5 item labels of 96). " +
      'Example: --approval \'{"title":"Compare invoice totals","groups":[{"title":"Periods","items":[{"label":"March"},{"label":"April"}]}]}\'',
  ).argParser((value) => {
    let data: unknown;
    try {
      data = JSON.parse(value);
    } catch {
      throw new InvalidArgumentError(
        "Supply a JSON object with a short title.",
      );
    }
    const result = approvalPresentationSchema.safeParse(data);
    if (!result.success) {
      throw new InvalidArgumentError(
        "Invalid approval copy. " +
          result.error.issues
            .map((issue) => {
              return issue.path.join(".") + " " + issue.message;
            })
            .join(", "),
      );
    }
    return result.data;
  });
}
