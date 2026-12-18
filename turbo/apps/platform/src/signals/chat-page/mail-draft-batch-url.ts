import {
  MAIL_DRAFT_BATCH_PATH,
  parseMailDraftBatchRefParams,
} from "@okouai/core/mail-draft-batch";

import { parseTrustedPlatformLink } from "./trusted-platform-url.ts";

export interface MailDraftBatchLink {
  readonly batchId: string;
  readonly originalUrl: string;
  readonly href: string;
}

export function parseMailDraftBatchUrl(
  value: string,
): MailDraftBatchLink | null {
  const url = parseTrustedPlatformLink(value)?.url;
  if (
    !url ||
    url.pathname !== MAIL_DRAFT_BATCH_PATH ||
    url.username ||
    url.password
  ) {
    return null;
  }
  const batchId = parseMailDraftBatchRefParams(url.searchParams, url.hash);
  return batchId === null
    ? null
    : { batchId, originalUrl: value, href: `${url.pathname}${url.search}` };
}
