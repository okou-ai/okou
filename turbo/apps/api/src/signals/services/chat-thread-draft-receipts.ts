import type {
  DraftReplacement,
  DraftReplacementReceipt,
  DraftSnapshot,
} from "@okouai/api-contracts/validators/chat-threads";
import type { ChatThreadDraftReplacement } from "@okouai/db/jsonb-contracts/chat-thread";
import { chatThreadDrafts } from "@okouai/db/schema/chat-thread-draft";
import { sql } from "drizzle-orm";
import { nullableDriverValueDecoder } from "../../lib/db-structured-result";
import { now } from "../../lib/time";

type Receipts = ChatThreadDraftReplacement | null | undefined;

// Delivery and independent replacement both retire the signed editor content.
export const draftReplacementWithoutSync =
  sql`${chatThreadDrafts.draftReplacement} #- '{current,sync}'`.mapWith(
    nullableDriverValueDecoder(chatThreadDrafts.draftReplacement),
  );

// Ordinary edits preserve the column. A legacy write supplies NULL and a
// conditional replacement supplies its new receipts in the proposed row.
export function replacementUpdate(sent: boolean, receipts: Receipts) {
  if (sent) {
    return draftReplacementWithoutSync;
  }
  return receipts === undefined ? undefined : sql`excluded.draft_replacement`;
}

// Keep a lost response recoverable for 30 days after supersession. Bound
// the row even if a single thread is repeatedly replaced within that window.
const receiptRetentionMs = 30 * 24 * 60 * 60 * 1000;
const maxPastReceipts = 128;

export function recordReplacement(
  previous: Receipts,
  replacement: DraftReplacement | null,
  sync: DraftSnapshot,
): ChatThreadDraftReplacement | undefined {
  if (!replacement) {
    return undefined;
  }
  const current = { ...replacement, sync };
  if (!previous) {
    return { current, history: [] };
  }
  const time = now();
  const { id, revision } = previous.current;
  const history = previous.history.filter((receipt) => {
    return receipt.expiresAt > time;
  });
  history.unshift({ id, revision, expiresAt: time + receiptRetentionMs });
  return { current, history: history.slice(0, maxPastReceipts) };
}

export function findReplacement(
  receipts: Receipts,
  id: string | undefined,
): DraftReplacementReceipt | undefined {
  if (!receipts || !id) {
    return undefined;
  }
  if (receipts.current.id === id) {
    return receipts.current;
  }
  const past = receipts.history.find((receipt) => {
    return receipt.id === id;
  });
  if (past && past.expiresAt > now()) {
    return { id, revision: past.revision };
  }
}
