import {
  MAIL_DRAFT_BATCH_PATH,
  parseMailDraftBatchParams,
  parseMailDraftBatchRefParams,
  type MailDraftBatch,
} from "@okouai/core/mail-draft-batch";

import { parseTrustedPlatformUrl } from "./trusted-platform-url.ts";

export interface MailDraftBatchDescriptor extends MailDraftBatch {
  readonly originalUrl: string;
  readonly href: string;
}

/** Stored batches a short review link may name, keyed by batch ID. */
export type MailDraftBatchRefs = ReadonlyMap<string, MailDraftBatch>;

/**
 * Recognizes both review link forms. A short link names a stored batch and is
 * a batch only once that batch has been read into `refs`; until then, or when
 * it is unavailable, the link stays ordinary text.
 */
export function parseMailDraftBatchUrl(
  value: string,
  refs?: MailDraftBatchRefs,
): MailDraftBatchDescriptor | null {
  const url = parseTrustedPlatformUrl(value);
  if (
    !url ||
    url.pathname !== MAIL_DRAFT_BATCH_PATH ||
    url.username ||
    url.password
  ) {
    return null;
  }
  const batchId = parseMailDraftBatchRefParams(url.searchParams, url.hash);
  const batch =
    batchId === null
      ? parseMailDraftBatchParams(url.searchParams, url.hash)
      : refs?.get(batchId);
  return batch
    ? {
        ...batch,
        originalUrl: value,
        href: `${url.pathname}${url.search}${url.hash}`,
      }
    : null;
}
