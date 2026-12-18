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
  receipts: Receipts,
  onItem: (item: MailReviewStreamItem) => void,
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
      if (!receipt || receipt.settled()) {
        continue;
      }
      if (item.failed) {
        receipt.reject(new Error("Mail review failed"));
      } else {
        receipt.resolve(item.draft);
        onItem({ mailDraftId: item.mailDraftId, draft: item.draft });
      }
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
  const queue: MailReviewStreamItem[] = [];
  let finished = false;
  let wake: DeferredPromise<void> | null = null;
  const notify = () => {
    if (wake && !wake.settled()) {
      wake.resolve();
    }
  };
  const done = (async () => {
    const [result] = await Promise.allSettled([
      readHeaders(
        client,
        batchId,
        receipts,
        (item) => {
          queue.push(item);
          notify();
        },
        signal,
      ),
    ]);
    finished = true;
    notify();
    for (const entry of receipts.values()) {
      if (!entry.settled()) {
        entry.reject(
          result.status === "rejected"
            ? result.reason
            : new Error("Incomplete mail review response"),
        );
      }
    }
  })();
  return {
    versions,
    async read(id: string): Promise<Review> {
      const receipt = receipts.get(id);
      if (!receipt) {
        throw new Error("Draft is not a member of the batch");
      }
      const draft = await Promise.race([receipt.promise, done]);
      if (draft === undefined) {
        throw new Error("Missing mail review result");
      }
      return draft;
    },
    async *items(): AsyncGenerator<readonly MailReviewStreamItem[]> {
      while (true) {
        if (queue.length > 0) {
          yield queue.splice(0);
          continue;
        }
        if (finished || signal.aborted) {
          return;
        }
        wake = createDeferredPromise<void>({ rejection: "owner" }, signal);
        await wake.promise;
        wake = null;
      }
    },
  };
}

export type MailReviewReader = ReturnType<typeof createMailReviewReader>;
