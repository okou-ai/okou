import { email, uuid } from "zod";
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

// Only promote a single, standalone link in the owning assistant event.
// The fragment keeps the request out of navigation queries. Neither the URL
// nor its presence in the transcript constitutes consent.
export function gmailAttachmentRequest(content: string, threadId: string) {
  const prefix = `/chats/${threadId}#gmail-attachment?`;
  if (!content.includes(prefix)) {
    return null;
  }
  const lines = content.split("\n").filter((line) => {
    return line.includes(prefix);
  });
  const line = lines[0]?.trim();
  if (!line || lines.length !== 1) {
    return null;
  }
  const originalUrl = /^\[[^\]]+\]\(([^)]+)\)$/u.exec(line)?.[1] ?? line;
  const path = originalUrl.startsWith(prefix)
    ? prefix
    : "https://app.okou.ai" + prefix;
  if (
    !originalUrl.startsWith(path) ||
    originalUrl.length > 8192 ||
    /[\s#]/u.test(originalUrl.slice(path.length))
  ) {
    return null;
  }
  return parseAttachmentTarget(
    originalUrl,
    new URLSearchParams(originalUrl.slice(path.length)),
  );
}

function parseAttachmentTarget(originalUrl: string, params: URLSearchParams) {
  const connectionId = params.get("connectionId");
  const messageId = params.get("messageId");
  const sender = params.get("from");
  const filenames = params.getAll("file");
  if (
    !connectionId ||
    !uuid().safeParse(connectionId).success ||
    !messageId ||
    !/^[a-f0-9]{1,32}$/iu.test(messageId) ||
    !sender ||
    !email().safeParse(sender).success ||
    params.size !== 3 + filenames.length ||
    !filenames.length ||
    filenames.length > GMAIL_ATTACHMENT_MAX_FILES ||
    new Set(filenames).size !== filenames.length ||
    filenames.some((name) => {
      return (
        !name.trim() ||
        name.length > 255 ||
        /[\p{Cc}\p{Cf}\p{Cs}\\/\uFFFD]/u.test(name)
      );
    })
  ) {
    return null;
  }
  return { originalUrl, connectionId, messageId, sender, filenames };
}

export type GmailAttachmentRequest = NonNullable<
  ReturnType<typeof gmailAttachmentRequest>
>;
