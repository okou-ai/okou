import {
  deviceVoiceContentTypeSchema,
  MAX_TOTAL_AUDIO_BYTES,
} from "@okouai/api-contracts/contracts/voice-clips";
import { MIMEType } from "node:util";
import { isAllowedUploadType } from "@okouai/core/upload-content-type";
import { safeSync, safeUriComponentDecode } from "../signals/utils";
import { MAX_ATTACHMENT_UPLOAD_BYTES } from "@okouai/core/upload-limits";

export { isAllowedUploadType };

/**
 * Upload limits shared by the presigned-URL prepare endpoint and its callers.
 *
 * The file body never passes through the api runtime — the browser /
 * CLI PUTs straight to R2 using the presigned URL. Large browser attachments
 * use multipart uploads with a bounded part count.
 */

export const MAX_UPLOAD_SIZE_BYTES = MAX_ATTACHMENT_UPLOAD_BYTES;
export const MAX_UPLOAD_SIZE_LABEL = "5 GB";
export const INTEGRATION_DOWNLOAD_MAX_BYTES = 100 * 1024 * 1024;
const GENERIC_UPLOAD_CONTENT_TYPE = "application/octet-stream";

function normalizeUploadContentType(contentType: string): string {
  return contentType.split(";")[0]?.trim().toLowerCase() ?? "";
}

export function parseContentLength(value: string | null): number | undefined {
  if (!value) {
    return undefined;
  }
  const size = Number(value);
  return Number.isSafeInteger(size) && size >= 0 ? size : undefined;
}

export function filenameFromContentDisposition(
  value: string | null,
): string | null {
  if (!value) {
    return null;
  }
  const utf8Match = value.match(/filename\*=UTF-8''([^;]+)/iu);
  if (utf8Match?.[1]) {
    const raw = utf8Match[1].trim();
    return safeUriComponentDecode(raw) ?? raw;
  }
  return value.match(/filename="([^"]+)"/iu)?.[1] ?? null;
}

export function sanitizeDownloadFilename(
  filename: string,
  fallback: string,
): string {
  return filename.trim().replace(/[/\\]/gu, "_").slice(0, 255) || fallback;
}

export function jsonErrorResponse(
  status: number,
  message: string,
  code: string,
): Response {
  return Response.json({ error: { message, code } }, { status });
}

export function buildDownloadFileHeaders(args: {
  readonly contentType: string;
  readonly filename: string;
  readonly contentLength?: string | null;
}): Headers {
  const headers = new Headers({
    "Content-Type": args.contentType,
    "X-File-Name": encodeURIComponent(args.filename),
    "X-File-Mimetype": args.contentType,
  });
  if (args.contentLength) {
    headers.set("Content-Length", args.contentLength);
  }
  return headers;
}

/**
 * Keep recognized MIME types and declared text charsets without inferring the
 * encoding of bytes uploaded directly to storage. Other web uploads remain
 * opaque bytes. Slack canonical assets use isAllowedUploadType as a separate gate.
 */
export function normalizeWebUploadContentType(contentType: string): string {
  const normalized = normalizeUploadContentType(contentType);
  if (!isAllowedUploadType(normalized)) {
    return GENERIC_UPLOAD_CONTENT_TYPE;
  }
  if (!normalized.startsWith("text/")) {
    return normalized;
  }

  const result = safeSync(() => {
    const charset = new MIMEType(contentType).params.get("charset");
    if (!charset) {
      return normalized;
    }
    return `${normalized}; charset=${new TextDecoder(charset).encoding}`;
  });
  // Unrecognized parameters retain the existing base-MIME behavior.
  return "ok" in result ? result.ok : normalized;
}

/** A device can stage one bounded lossless voice file with its Chat send scope. */
export function isDeviceVoiceUpload(contentType: string, size: number) {
  const headerBytes = contentType === "audio/flac" ? 42 : 44;
  return (
    deviceVoiceContentTypeSchema.safeParse(contentType).success &&
    size > headerBytes &&
    size <= MAX_TOTAL_AUDIO_BYTES
  );
}
