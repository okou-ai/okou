import { uuid } from "zod";
import { v5 as uuidv5 } from "uuid";
import type { GmailAutomationEventConfig } from "../contracts/workflows";

export const GMAIL_MAILBOX_REQUIRED = "GMAIL_MAILBOX_REQUIRED";

// Both the automation and its callback use the same stable ID in separate
// tables. Neither is an access token. Approval always requires a web session.
export function gmailTriggerId(threadId: string, eventId: string) {
  return uuidv5(
    `${threadId.toLowerCase()}:${eventId.toLowerCase()}`,
    "5aa21bf4-8499-4f5c-94b5-36c5f45942cd",
  );
}

export function gmailTriggerUrl(
  threadId: string,
  workflowId: string,
  config: GmailAutomationEventConfig,
  mailbox?: string,
) {
  const params = new URLSearchParams({
    workflowId,
    config: JSON.stringify(config),
  });
  if (mailbox) {
    params.set("mailbox", mailbox);
  }
  return `/chats/${threadId}#gmail-trigger?${params.toString()}`;
}

// Keep filters in the chat fragment. Only the server decodes the trigger,
// from the persisted output. The preview and the approval must match it.
export function gmailTriggerLink(content: string, threadId: string) {
  const prefix = `/chats/${threadId}#gmail-trigger?`;
  if (!content.includes(prefix) || !uuid().safeParse(threadId).success) {
    return null;
  }
  const lines = content.split("\n").filter((line) => {
    return line.includes(prefix);
  });
  const line = lines[0]?.trim();
  if (!line || lines.length !== 1) {
    return null;
  }
  const link = /^\[[^\]]+\]\(([^)]+)\)$/u.exec(line)?.[1] ?? line;
  if (
    !link.startsWith(prefix) ||
    link.length > 8192 ||
    /[\s#]/u.test(link.slice(prefix.length))
  ) {
    return null;
  }
  return link;
}
