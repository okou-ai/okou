import type { projectEventQueryResultSchema } from "@okouai/api-contracts/validators/projects";
import {
  chatThreadEventSchema,
  chatThreadSnapshotProjectionSchema,
} from "@okouai/api-contracts/validators/chat-threads";
import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import type { SyncFrontierStream } from "@okouai/api-contracts/contracts/sync-frontier";
import { array, number, object, uuid, type infer as zInfer } from "zod";

export interface ChatDatabaseIdentity {
  readonly userId: string;
  readonly orgId: string;
}

export interface ChatEventDataKey {
  readonly kind: "chat-event";
  readonly threadId: string;
}

export interface ChatThreadEventDataKey {
  readonly kind: "chat-thread-event";
}

export interface ProjectEventDataKey {
  readonly kind: "project-event";
}

export type ChatDatabaseDataKey =
  ChatEventDataKey | ChatThreadEventDataKey | ProjectEventDataKey;

type ChatDatabaseConsistency = "cache-only" | "catch-up";

export type ChatDatabaseQuery<TKey extends ChatDatabaseDataKey> =
  | {
      readonly dataKey: TKey;
      readonly afterSeqId: number | null;
      readonly consistency: ChatDatabaseConsistency;
      /** Optional chat-event sequence watermark; skip HTTP catch-up when cached cursor already covers it. */
      readonly syncThroughSeqId?: number;
      /** Optional member sync frontier decision to skip or short-circuit startup reads. */
      readonly frontier?: SyncFrontierStream;
    }
  | {
      readonly dataKey: TKey & ChatEventDataKey;
      readonly consistency: ChatDatabaseConsistency;
      /** Inclusive through the next terminal event or the cached tail. */
      readonly runFromEventId: string;
    }
  | {
      readonly dataKey: TKey & ChatEventDataKey;
      readonly consistency: ChatDatabaseConsistency;
      readonly eventId: string;
    };

// IndexedDB holds materialized thread data, never a URL that expires
// independently of its cache lifetime.
const chatThreadSnapshotSchema = object({
  chatThreads: array(chatThreadSnapshotProjectionSchema),
  latestEventId: uuid().nullable(),
  latestSeqId: number().int().positive().nullable(),
});

export const chatThreadEventQueryResultSchema = object({
  snapshot: chatThreadSnapshotSchema.nullable(),
  events: array(chatThreadEventSchema),
}).strict();

export type ChatThreadEventQueryResult = zInfer<
  typeof chatThreadEventQueryResultSchema
>;

interface ChatDatabaseDatasetMap {
  readonly "project-event": {
    readonly dataKey: ProjectEventDataKey;
    readonly result: zInfer<typeof projectEventQueryResultSchema>;
  };
  readonly "chat-event": {
    readonly dataKey: ChatEventDataKey;
    readonly result: ChatEventRow[];
  };
  readonly "chat-thread-event": {
    readonly dataKey: ChatThreadEventDataKey;
    readonly result: ChatThreadEventQueryResult;
  };
}

export type ChatDatabaseQueryResult<TKey extends ChatDatabaseDataKey> =
  ChatDatabaseDatasetMap[TKey["kind"]]["result"];
