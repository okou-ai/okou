import { v5 as uuidv5 } from "uuid";

export const GMAIL_MAILBOX_REQUIRED = "GMAIL_MAILBOX_REQUIRED";

// Both the automation and its callback use the same stable ID in separate
// tables. Neither is an access token. Approval always requires a web session.
export function gmailTriggerId(threadId: string, eventId: string) {
  return uuidv5(
    `${threadId.toLowerCase()}:${eventId.toLowerCase()}`,
    "5aa21bf4-8499-4f5c-94b5-36c5f45942cd",
  );
}
