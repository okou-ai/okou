import { isGmailRunFile } from "@okouai/api-contracts/validators/gmail-attachments";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { appendCapturedPreviewBypassToUrl } from "../../lib/preview-bypass-cookie.ts";
import { resolveApiBase } from "../api-base.ts";

export function canonicalUserMessageFileUrl(fileId: string): string {
  const url = new URL("/api/web/file-url", resolveApiBase());
  url.searchParams.set("file_id", fileId);
  appendCapturedPreviewBypassToUrl(url);
  return url.toString();
}

/** Copy and image navigation use original file IDs, even for annotated images. */
export function userMessageFileParts(
  document: UserMessageDocument | undefined,
) {
  return (document?.parts ?? []).filter(
    (
      part,
    ): part is Extract<
      UserMessageDocument["parts"][number],
      { type: "file" }
    > => {
      return part.type === "file" && !isGmailRunFile(part);
    },
  );
}
