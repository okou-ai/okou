import { operationDetails } from "./workspace-operation";
import type {
  ChatAction,
  ChatActionDialog,
  ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import { computerAccessHours } from "@okouai/api-contracts/validators/computer-access";
import type { ActionRow } from "./chat-action-continuation";
import { approvalCopy, type ApprovalCopy } from "./chat-action-copy";
import { remoteDetails, permissionGroups } from "./chat-action-groups";

type Args<T extends ChatAction["actionType"]> = Extract<
  ChatAction,
  { actionType: T }
>["arguments"];

export function channelName(channel: Args<"channel.connect">["channel"]) {
  return {
    agentphone: "Phone (SMS and iMessage)",
    slack: "Slack",
    teams: "Microsoft Teams",
    wechat: "WeChat",
    feishu: "Feishu",
    lark: "Lark",
    github: "GitHub",
    telegram: "Telegram",
    discord: "Discord",
    email: "Email",
    whatsapp: "WhatsApp",
  }[channel];
}

export function permissionWarning(
  items: Args<"connector.permission">["items"],
) {
  const warnings = new Set<string>();
  for (const { connectorSlug, permission } of items) {
    if (connectorSlug === "slack" && permission === "chat:write") {
      warnings.add("Slack messages can be sent as you.");
    }
    if (
      connectorSlug === "gmail" &&
      (permission === "messages.send" || permission === "drafts.send")
    ) {
      warnings.add("Email can be sent directly from your Gmail account.");
    }
  }
  return [...warnings];
}

export function triggerSummary({
  mailbox,
  eventConfig: rule,
}: Args<"gmail.trigger">) {
  const condition =
    rule.event === "label_applied"
      ? "Label applied · " + rule.labelName
      : rule.threadId
        ? "New messages in one thread"
        : rule.match && Object.keys(rule.match).length
          ? "New messages matching filters · " +
            Object.keys(rule.match).join(", ")
          : "All incoming messages";
  return condition + (mailbox ? " · " + mailbox : "");
}

function deviceHistory(
  row: ActionRow,
  { items }: Args<"remote.access">,
  dialog: ChatActionDialog,
  copy: ApprovalCopy,
) {
  const names = new Map<string, { displayName: string }>();
  for (const [index, item] of items.entries()) {
    const name = dialog.details[index] ?? "";
    // Older snapshots appended the exact operation list and reason to the name.
    const service = item.service === "control" ? "Control" : "Network";
    const suffix =
      " · " +
      service +
      " (" +
      item.operations.join(", ") +
      ") — " +
      item.reason;
    names.set(item.deviceId, {
      displayName: name.endsWith(suffix) ? name.slice(0, -suffix.length) : name,
    });
  }
  const skipped =
    row.result && "offlineDeviceIds" in row.result
      ? row.result.offlineDeviceIds
      : undefined;
  const scope = remoteDetails(
    items,
    names,
    copy,
    skipped ? new Set(skipped) : undefined,
  );
  const english = copy === approvalCopy();
  dialog.title =
    copy.access +
    " · " +
    (names.size === 1
      ? names.get(items[0]!.deviceId)!.displayName
      : english
        ? names.size + " devices"
        : copy.devices + " × " + names.size);
  dialog.description = scope.description;
  dialog.groups = scope.groups;
  dialog.details = [copy.scope];
  if (skipped?.length) {
    dialog.title = !english
      ? skipped.length === names.size
        ? copy.none
        : copy.granted +
          " · " +
          (names.size - skipped.length) +
          "/" +
          names.size
      : skipped.length === names.size
        ? "All devices offline · No access granted"
        : names.size -
          skipped.length +
          " of " +
          names.size +
          " devices granted access";
    dialog.details.unshift(copy.offline + " × " + skipped.length);
  } else if (!skipped && row.outcome === "approved") {
    dialog.details.push(copy.unknown);
  }
}

function providerScopeLabel(value: string) {
  switch (value) {
    case "ALLOW_ONCE": {
      return "This request only";
    }
    case "ALLOW_TOOL_ALWAYS": {
      return "Always allow this tool";
    }
    case "ALLOW_RESOURCE_ALWAYS": {
      return "Always allow for this resource";
    }
    case "ALLOW_AUDIENCE_ALWAYS": {
      return "Always allow for the selected recipients";
    }
    case "ALLOW_OWNER_ALWAYS": {
      return "Always allow for the selected owner";
    }
  }
}
function purchaseReceipt(receipt: string | undefined) {
  switch (receipt) {
    case "approved": {
      return "Purchase approved · Payment unconfirmed";
    }
    case "submitted": {
      return "Purchase submitted · Payment unconfirmed";
    }
    case "succeeded": {
      return "Purchase succeeded on Link";
    }
    case "denied": {
      return "Purchase declined";
    }
    case "failed": {
      return "Purchase failed";
    }
    case "expired": {
      return "Purchase request expired";
    }
    case "canceled": {
      return "Purchase cancelled";
    }
    default: {
      return "Link purchase request";
    }
  }
}

function decisionTime(date: Date) {
  return date.toISOString().slice(0, 16).replace("T", " ") + " UTC";
}

function resetReceipt(row: ActionRow) {
  const receipt =
    row.result && "receipt" in row.result ? row.result.receipt : undefined;
  switch (receipt) {
    case "reset": {
      return "Codex usage reset";
    }
    case "noCredit": {
      return "No reset credit available";
    }
    case "nothingToReset": {
      return "No usage needed resetting";
    }
    case "alreadyRedeemed": {
      return "Reset credit already redeemed";
    }
    default: {
      return "Reset approved, provider confirmation pending";
    }
  }
}

function connectionHistory(
  row: ActionRow,
  request: ChatAction,
  dialog: ChatActionDialog,
) {
  const result = row.result;
  const receipt = result && "receipt" in result ? result.receipt : undefined;
  switch (request.actionType) {
    case "connector.account": {
      const { target, connectionId } = request.arguments;
      dialog.title =
        "Account access · " +
        (target.kind === "builtin" ? target.connectorSlug : "Custom connector");
      if (dialog.details.includes(connectionId)) {
        dialog.details = [];
        dialog.description = row.dialog.title
          .replace(/^Allow access to /u, "")
          .replace(/\?$/u, "");
      }
      break;
    }
    case "connector.connect": {
      const { connectorSlug, connectionId } = request.arguments;
      const name = connectorSlug.startsWith("custom:")
        ? "Custom connector"
        : connectorSlug;
      dialog.title = connectionId
        ? "Account reconnection"
        : "Account connection";
      dialog.description = row.dialog.title.includes("custom:")
        ? name
        : row.dialog.title.replace(/^(?:Connect|Reconnect) /u, "");
      break;
    }
    case "connector.authorize": {
      dialog.title = "Account authorization";
      dialog.description =
        dialog.details.length > 1
          ? "Requested scopes"
          : "Scope details were not recorded.";
      break;
    }
    case "channel.connect": {
      dialog.title = channelName(request.arguments.channel) + " connection";
      dialog.description =
        receipt === "connected" ? "Connection confirmed." : "Channel setup";
      break;
    }
    case "browser.authorize": {
      dialog.title = "Cloud browser access";
      dialog.description = "This chat only";
      break;
    }
    case "bank.access": {
      dialog.title = "Read-only bank access";
      dialog.details = [];
      break;
    }
  }
}
function providerHistory(
  row: ActionRow,
  request: ChatAction,
  dialog: ChatActionDialog,
  status: ChatActionView["status"],
) {
  const result = row.result;
  const receipt = result && "receipt" in result ? result.receipt : undefined;
  switch (request.actionType) {
    case "subscription.reset": {
      dialog.title =
        status === "approved" || status === "completed"
          ? resetReceipt(row)
          : "Codex usage reset request";
      dialog.description = "Account and usage at the time of the request";
      break;
    }
    case "wallet.connect": {
      dialog.title = "Link wallet connection";
      dialog.description = "Purchases require separate approval.";
      break;
    }
    case "wallet.approval": {
      dialog.title =
        (row.dialog.title.includes("test purchase") ? "Test · " : "") +
        purchaseReceipt(receipt);
      dialog.details = row.dialog.details.slice(0, 1);
      break;
    }
  }
}
function decisionDetails(
  row: ActionRow,
  request: ChatAction,
  dialog: ChatActionDialog,
  copy: ApprovalCopy,
) {
  const result = row.result;
  if (row.resolvedAt) {
    dialog.details.unshift(
      copy.decision + " · " + decisionTime(row.resolvedAt),
    );
  }
  if (
    result &&
    "choice" in result &&
    result.choice === "approve" &&
    result.duration
  ) {
    const hours = computerAccessHours[result.duration];
    // Only a new grant has the selected expiry. Existing grants keep their original policy.
    const retainedAccount =
      "existingAccount" in result && result.existingAccount;
    if (retainedAccount) {
      dialog.details.push("Previously allowed · Original expiry retained");
    }
    const retainedAll =
      request.actionType === "connector.permission" &&
      "retained" in result &&
      result.retained?.length === request.arguments.items.length;
    if (
      !retainedAccount &&
      !retainedAll &&
      "grantUntil" in result &&
      result.grantUntil
    ) {
      dialog.details.push(
        copy.expiry + " · " + decisionTime(new Date(result.grantUntil)),
      );
    }
    dialog.details.unshift(
      copy.duration + " · " + (hours === null ? copy.always : result.duration),
    );
  }
}

function workspaceReceipt(row: ActionRow) {
  if (row.outcome !== "cancelled") {
    // The claim survives a disconnect even if no final receipt was saved.
    return "Result unconfirmed. Check Google. Do not repeat this request.";
  }
  const receipt =
    row.result && "receipt" in row.result ? row.result.receipt : undefined;
  switch (receipt) {
    case "blocked": {
      return "Google access changed or approval expired. No request sent.";
    }
    case "permissionChanged": {
      return "Could not verify the Drive permission. No change made.";
    }
    case "rejected": {
      return "Google declined this request.";
    }
    case "incomplete": {
      return "Google accepted the request, but the result is unavailable. Check Google before trying again.";
    }
    default: {
      return "Outcome unclear. Check Google before trying again.";
    }
  }
}

function reviewHistory(
  row: ActionRow,
  request: ChatAction,
  dialog: ChatActionDialog,
) {
  const result = row.result;
  switch (request.actionType) {
    case "gmail.attachment": {
      const { sender, filenames } = request.arguments;
      dialog.title = "One-time Gmail attachment access";
      dialog.description = "From " + sender;
      dialog.details = filenames;
      break;
    }
    case "gmail.trigger": {
      const trigger =
        result && "trigger" in result ? result.trigger : undefined;
      dialog.title = trigger
        ? "Gmail automation · " + trigger.name
        : "Recurring Gmail automation";
      dialog.description = triggerSummary({
        ...request.arguments,
        mailbox: trigger?.mailbox ?? request.arguments.mailbox,
      });
      break;
    }
    case "email.review": {
      dialog.title =
        result && "receipt" in result && result.receipt === "sent"
          ? "Email sent"
          : "Email review";
      if (dialog.description.startsWith("Check recipients,")) {
        dialog.description = "Email draft";
      }
      break;
    }
    case "mcp.elicitation": {
      dialog.title =
        "confirmation" in request.arguments.payload
          ? "Tool access request"
          : "Tool input request";
      if (result && "providerScope" in result && result.providerScope) {
        const label = providerScopeLabel(result.providerScope);
        if (label) {
          dialog.details.push(label);
        }
      }
      break;
    }
  }
}

// Only display known receipt fields. The stored answer may contain private
// form values and the continuation prompt is never display copy.
function permissionHistory(
  row: ActionRow,
  { items }: Args<"connector.permission">,
  dialog: ChatActionDialog,
) {
  const result = row.result;
  dialog.title = "Connector permissions";
  dialog.details = permissionWarning(items);
  dialog.groups = permissionGroups(items);
  if (result && "retained" in result && result.retained?.length) {
    dialog.details.push(
      "Previously allowed · Original expiry retained · " +
        result.retained.join(", "),
    );
  }
}

function workspaceHistory(
  row: ActionRow,
  { operation }: Args<"google.workspace">,
  dialog: ChatActionDialog,
) {
  // Keep only the reviewed scope and the receipt. The connection prompt
  // and warnings about an upcoming action no longer apply.
  dialog.details = operationDetails(operation);
  if (row.outcome && row.outcome !== "denied" && !row.continuationEventId) {
    dialog.details.unshift(dialog.title);
    dialog.title = workspaceReceipt(row);
  }
}

export function historyDialog(
  row: ActionRow,
  request: ChatAction,
  dialog: ChatActionDialog,
  status: ChatActionView["status"],
  copy: ApprovalCopy,
) {
  switch (request.actionType) {
    case "remote.access": {
      deviceHistory(row, request.arguments, dialog, copy);
      break;
    }
    case "connector.permission": {
      permissionHistory(row, request.arguments, dialog);
      break;
    }
    case "connector.account":
    case "connector.connect":
    case "connector.authorize":
    case "channel.connect":
    case "browser.authorize":
    case "bank.access": {
      connectionHistory(row, request, dialog);
      break;
    }
    case "subscription.reset":
    case "wallet.connect":
    case "wallet.approval": {
      providerHistory(row, request, dialog, status);
      break;
    }
    case "google.workspace": {
      workspaceHistory(row, request.arguments, dialog);
      break;
    }
    case "gmail.attachment":
    case "gmail.trigger":
    case "email.review":
    case "mcp.elicitation": {
      reviewHistory(row, request, dialog);
      break;
    }
  }
  decisionDetails(row, request, dialog, copy);
}
