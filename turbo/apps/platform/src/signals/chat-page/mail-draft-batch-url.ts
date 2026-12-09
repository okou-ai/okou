import type {
  MailDraftBatchMember,
  StoredMailDraftBatch,
} from "@okouai/api-contracts/contracts/mail";
import {
  MAIL_DRAFT_BATCH_PATH,
  parseMailDraftBatchRefParams,
} from "@okouai/core/mail-draft-batch";

import { parseTrustedPlatformUrl } from "./trusted-platform-url.ts";

export interface MailDraftBatchDescriptor {
  /** The stored batch; it, not the link, owns membership and title. */
  readonly batchId: string;
  readonly title: string;
  readonly mailDraftIds: readonly string[];
  /** Each member's provider and status as of the batch read, in order. */
  readonly members: readonly MailDraftBatchMember[];
  readonly originalUrl: string;
  readonly href: string;
}

/** Stored batches a review link may name, keyed by batch ID. */
export type MailDraftBatchRefs = ReadonlyMap<string, StoredMailDraftBatch>;

export function mailDraftBatchDescriptor(
  batchId: string,
  batch: StoredMailDraftBatch,
  originalUrl: string,
  href: string,
): MailDraftBatchDescriptor {
  return {
    batchId,
    title: batch.title,
    mailDraftIds: batch.drafts.map((member) => {
      return member.mailDraftId;
    }),
    members: batch.drafts,
    originalUrl,
    href,
  };
}

/**
 * A review link names a stored batch. It is a batch only once that batch has
 * been read into `refs`; until then, or when it is unavailable, the link stays
 * ordinary text.
 */
export function parseMailDraftBatchUrl(
  value: string,
  refs: MailDraftBatchRefs | undefined,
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
  const batch = batchId === null ? undefined : refs?.get(batchId);
  return batchId !== null && batch
    ? mailDraftBatchDescriptor(
        batchId,
        batch,
        value,
        `${url.pathname}${url.search}`,
      )
    : null;
}
