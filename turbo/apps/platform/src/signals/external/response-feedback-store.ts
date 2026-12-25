import type { ChatResponseFeedbackRating } from "@okouai/api-contracts/contracts/chat-response-feedback";
import { openDB, type DBSchema } from "idb";
import { observeClientOperation } from "../../lib/client-telemetry.ts";
import { runIndexedDbTransaction } from "./indexeddb-client.ts";

interface FeedbackOwner {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
}

interface FeedbackDatabase extends DBSchema {
  ratings: {
    key: [string, string, string, string];
    value: FeedbackOwner & {
      runId: string;
      rating: ChatResponseFeedbackRating;
    };
    indexes: { byThread: [string, string, string] };
  };
}

// Keep ratings independent of the rebuildable chat event cache.
async function openFeedbackStore() {
  const db = await observeClientOperation(
    { event_name: "indexeddb.open", database: "response_feedback" },
    () => {
      return openDB<FeedbackDatabase>("okou-response-feedback", 1, {
        upgrade(database) {
          const thread = ["userId", "orgId", "threadId"];
          const store = database.createObjectStore("ratings", {
            keyPath: [...thread, "runId"],
          });
          store.createIndex("byThread", thread);
        },
      });
    },
  );
  return {
    db,
    [Symbol.dispose]() {
      db.close();
    },
  };
}

export async function readResponseFeedback({
  userId,
  orgId,
  threadId,
}: FeedbackOwner) {
  using store = await openFeedbackStore();
  return await runIndexedDbTransaction(
    {
      database: "response_feedback",
      template: "ratings.byThread",
      transaction_mode: "readonly",
    },
    () => {
      return store.db.transaction("ratings", "readonly");
    },
    async (tx, track) => {
      return await track(
        tx.store.index("byThread").getAll([userId, orgId, threadId]),
      );
    },
  );
}

export async function writeResponseFeedback(
  { userId, orgId, threadId }: FeedbackOwner,
  runId: string,
  rating: ChatResponseFeedbackRating | null,
  signal: AbortSignal,
): Promise<void> {
  using store = await openFeedbackStore();
  signal.throwIfAborted();
  await runIndexedDbTransaction(
    {
      database: "response_feedback",
      template: rating ? "ratings.put" : "ratings.delete",
      transaction_mode: "readwrite",
    },
    () => {
      return store.db.transaction("ratings", "readwrite");
    },
    async (tx, track) => {
      if (rating) {
        await track(tx.store.put({ userId, orgId, threadId, runId, rating }));
      } else {
        await track(tx.store.delete([userId, orgId, threadId, runId]));
      }
    },
  );
}
