import { mailContract } from "@okouai/api-contracts/client/mail";
import {
  mailReviewItemSchema,
  type MailReviewDraft,
} from "@okouai/api-contracts/validators/mail";

import { createDeferredPromise, type DeferredPromise } from "../utils.ts";
import { accept } from "../../lib/accept.ts";
import type { ApiClientFactory } from "../api-client.ts";

type Review = MailReviewDraft | null;
type Receipts = Map<string, DeferredPromise<Review>>;

export interface MailReviewStreamItem {
  readonly mailDraftId: string;
  readonly draft: Review;
}

async function readHeaders(
  client: ApiClientFactory,
  batchId: string,
  onLines: (lines: string[]) => void,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const response = await accept(
    client(mailContract).reviewBatch({
      params: { batchId },
      extraHeaders: { Accept: "application/x-ndjson" },
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  const decoder = new TextDecoder();
  let pending = "";
  for await (const value of response.body) {
    signal.throwIfAborted();
    const lines = (pending + decoder.decode(value, { stream: true })).split(
      "\n",
    );
    pending = lines.pop()!;
    onLines(lines);
  }
}

function collectReviewItems(
  lines: readonly string[],
  receipts: Receipts,
  items: MailReviewStreamItem[],
) {
  for (const line of lines) {
    const item = mailReviewItemSchema.parse(JSON.parse(line));
    const receipt = receipts.get(item.mailDraftId);
    if (!receipt || receipt.settled()) {
      continue;
    }
    if (item.failed) {
      receipt.reject(new Error("Mail review failed"));
    } else {
      receipt.resolve(item.draft);
      items.push({ mailDraftId: item.mailDraftId, draft: item.draft });
    }
  }
}

// One stream per batch opening, even when its rows were registered by
// different cards. A broken stream fails only the rows still awaiting data.
export function createMailReviewReader(
  client: ApiClientFactory,
  batchId: string,
  ids: readonly string[],
  versions: ReadonlyMap<string, number>,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const receipts: Receipts = new Map();
  for (const id of ids) {
    receipts.set(
      id,
      createDeferredPromise<Review>({ rejection: "owner" }, signal),
    );
  }
  const items = new ReadableStream<readonly MailReviewStreamItem[]>({
    async start(controller) {
      const abort = () => {
        controller.error(signal.reason);
      };
      signal.addEventListener("abort", abort, { once: true });
      const batch: MailReviewStreamItem[] = [];
      const flush = () => {
        if (batch.length > 0 && !signal.aborted) {
          controller.enqueue(batch.splice(0));
        }
      };
      const [result] = await Promise.allSettled([
        readHeaders(
          client,
          batchId,
          (lines) => {
            collectReviewItems(lines, receipts, batch);
            flush();
          },
          signal,
        ),
      ]);
      signal.removeEventListener("abort", abort);
      if (signal.aborted) {
        return;
      }
      // Keep verified rows even if a later line in the same chunk was invalid.
      flush();
      controller.close();
      for (const entry of receipts.values()) {
        if (!entry.settled()) {
          entry.reject(
            result.status === "rejected"
              ? result.reason
              : new Error("Incomplete mail review response"),
          );
        }
      }
    },
  });
  return {
    versions,
    items,
    async read(id: string): Promise<Review> {
      const receipt = receipts.get(id);
      if (!receipt) {
        throw new Error("Draft is not a member of the batch");
      }
      return await receipt.promise;
    },
  };
}

export type MailReviewReader = ReturnType<typeof createMailReviewReader>;
