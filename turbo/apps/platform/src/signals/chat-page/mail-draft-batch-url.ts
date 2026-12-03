import {
  MAIL_DRAFT_BATCH_PATH,
  parseMailDraftBatchParams,
  type MailDraftBatch,
} from "@okouai/core/mail-draft-batch";

import { parseTrustedPlatformUrl } from "./trusted-platform-url.ts";

export interface MailDraftBatchDescriptor extends MailDraftBatch {
  readonly originalUrl: string;
  readonly href: string;
}

export function parseMailDraftBatchUrl(
  value: string,
): MailDraftBatchDescriptor | null {
  const url = parseTrustedPlatformUrl(value);
  if (
    !url ||
    url.pathname !== MAIL_DRAFT_BATCH_PATH ||
    url.username ||
    url.password ||
    url.hash
  ) {
    return null;
  }
  const batch = parseMailDraftBatchParams(url.searchParams);
  return batch
    ? {
        ...batch,
        originalUrl: value,
        href: `${url.pathname}${url.search}${url.hash}`,
      }
    : null;
}
