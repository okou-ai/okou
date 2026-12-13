import type {
  MailDraftBatchMember,
  StoredMailDraftBatch,
} from "@okouai/api-contracts/contracts/mail";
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

export interface MailDraftBatchDescriptor extends MailDraftBatchLink {
  readonly title: string;
  readonly mailDraftIds: readonly string[];
  /** Each member's provider and status as of the batch read, in order. */
  readonly members: readonly MailDraftBatchMember[];
}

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
