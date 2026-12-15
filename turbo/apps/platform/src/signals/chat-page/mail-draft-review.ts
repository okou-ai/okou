import { mailContract } from "@okouai/api-contracts/client/mail";
import {
  MAIL_REVIEW_LIMIT,
  mailReviewItemSchema,
  type MailReviewDraft,
} from "@okouai/api-contracts/validators/mail";
import pLimit from "p-limit";

import { createDeferredPromise, type DeferredPromise } from "../utils.ts";
import { accept } from "../../lib/accept.ts";
import type { ApiClientFactory } from "../api-client.ts";

type Review = MailReviewDraft | null;
type Receipts = Map<string, DeferredPromise<Review>>;

async function readHeaders(
  client: ApiClientFactory,
  receipts: Receipts,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const response = await accept(
    client(mailContract).reviewDrafts({
      body: { mailDraftIds: [...receipts.keys()] },
      extraHeaders: { Accept: "application/x-ndjson" },
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let pending = "";
  while (true) {
    const { done, value } = await reader.read();
    signal.throwIfAborted();
    if (done) {
      break;
    }
    const lines = (pending + decoder.decode(value, { stream: true })).split(
      "\n",
    );
    pending = lines.pop()!;
    for (const line of lines) {
      const item = mailReviewItemSchema.parse(JSON.parse(line));
      const receipt = receipts.get(item.mailDraftId);
      if (!receipt) {
        continue;
      }
      receipts.delete(item.mailDraftId);
      if (item.failed) {
        receipt.reject(new Error("Mail review failed"));
      } else {
        receipt.resolve(item.draft);
      }
    }
  }
  if (receipts.size) {
    throw new Error("Incomplete mail review response");
  }
}

// Collect reads from the same render turn and owner. Each row observes both
// its own result and the shared stream so a disconnect only fails pending rows.
export function createMailReviewReader() {
  const limit = pLimit(1);
  let group:
    | { signal: AbortSignal; receipts: Receipts; done: Promise<void> }
    | undefined;
  return async (
    client: ApiClientFactory,
    id: string,
    signal: AbortSignal,
  ): Promise<Review> => {
    signal.throwIfAborted();
    if (
      !group ||
      group.signal !== signal ||
      group.receipts.size >= MAIL_REVIEW_LIMIT ||
      group.receipts.has(id)
    ) {
      const receipts: Receipts = new Map();
      const done = (async () => {
        await Promise.resolve();
        if (group?.receipts === receipts) {
          group = undefined;
        }
        const [result] = await Promise.allSettled([
          limit(() => {
            return readHeaders(client, receipts, signal);
          }),
        ]);
        if (result.status === "rejected") {
          for (const entry of receipts.values()) {
            if (!entry.settled()) {
              entry.reject(result.reason);
            }
          }
        }
      })();
      group = { signal, receipts, done };
    }
    const receipt = createDeferredPromise<Review>(
      { rejection: "owner" },
      signal,
    );
    group.receipts.set(id, receipt);
    const draft = await Promise.race([receipt.promise, group.done]);
    if (draft === undefined) {
      throw new Error("Missing mail review result");
    }
    return draft;
  };
}
