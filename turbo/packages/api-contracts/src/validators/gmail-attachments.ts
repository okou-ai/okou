import { v5 as uuidv5 } from "uuid";

export const GMAIL_ATTACHMENT_MAX_BYTES = 25 * 1024 * 1024;
export const GMAIL_ATTACHMENT_MAX_FILES = 10;

// A receipt identifies a card across devices and transcript reloads. It is
// never an authorization token, and cannot be used to read the files.
export function gmailAttachmentInputId(threadId: string, eventId: string) {
  return uuidv5(
    `${threadId.toLowerCase()}:${eventId.toLowerCase()}`,
    "2ceda042-94b5-46b8-a2d9-fc3dcfa31222",
  );
}

// Distinguish temporary input handles from the UUIDs of durable uploads,
// even after the private object and its cleanup record are gone.
export const GMAIL_RUN_FILE_PREFIX = "gmail_run_";

export function isGmailRunFile(part: { type: string; fileId?: string }) {
  return (
    part.type === "file" &&
    part.fileId?.startsWith(GMAIL_RUN_FILE_PREFIX) === true
  );
}

// Match the assistant's standalone handoff link on both sides. A mention in
// an unrelated URL, or a different chat's link, cannot identify this card.
export function hasGmailAttachmentRequest(content: string, threadId: string) {
  const path = `/chats/${threadId}#gmail-attachment`;
  if (!content.includes(path)) {
    return false;
  }
  return content.split("\n").some((line) => {
    const text = line.trim();
    const target = /^\[[^\]]+\]\(([^)]+)\)$/u.exec(text)?.[1] ?? text;
    return target === path || target === "https://app.okou.ai" + path;
  });
}
