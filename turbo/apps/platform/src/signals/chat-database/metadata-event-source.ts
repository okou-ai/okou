import { DEVICE_FIELDS_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { projectsContract } from "@okouai/api-contracts/client/projects";
import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import {
  projectEventSchema,
  projectSnapshotArchiveSchema,
} from "@okouai/api-contracts/validators/projects";
import { chatThreadSnapshotArchiveSchema } from "@okouai/api-contracts/validators/chat-threads";
import type { SyncFrontierStream } from "@okouai/api-contracts/contracts/sync-frontier";
import type { IDBPDatabase } from "idb";

import { fetchStartupResource } from "../../lib/resource-fetch.ts";
import type { ChatDatabaseClientFactory } from "./runtime.ts";
import { createStrictIdbChatThreadEventStores } from "../external/idb-chat-thread-event-store.ts";
import { createIdbProjectEventStores } from "../external/idb-project-event-store.ts";
import {
  metadataEventCursor,
  type MetadataEvent,
  type MetadataSnapshot,
  type MetadataEventResult,
  type MetadataEventStores,
} from "../external/idb-metadata-event-store.ts";
import { ChatDatabaseHttpError } from "./http-error.ts";
import { CHAT_THREAD_EVENT_LOG_SNAPSHOT_REBASE_THRESHOLD } from "./event-log-policy.ts";

export interface MetadataEventSource<
  TSnapshot extends MetadataSnapshot,
  TEvent extends MetadataEvent,
> {
  readonly dataset: "project-event" | "chat-thread-event";
  readonly rebase?: {
    readonly threshold: number;
    readonly snapshotIfNewer: (
      afterSeqId: number,
      signal: AbortSignal,
    ) => Promise<TSnapshot | null>;
  };
  readonly createStores: (
    getDb: () => Promise<IDBPDatabase>,
  ) => MetadataEventStores<TSnapshot, TEvent>;
  readonly snapshot: (signal: AbortSignal) => Promise<TSnapshot>;
  readonly emptySnapshot: () => TSnapshot;
  readonly snapshotFromFrontierUrl: (
    frontier: SyncFrontierStream,
    signal: AbortSignal,
  ) => Promise<TSnapshot>;
  readonly events: (
    after: number | null,
    signal: AbortSignal,
  ) => Promise<
    | { readonly expired: true }
    | {
        readonly expired: false;
        readonly events: TEvent[];
        readonly hasMore: boolean;
      }
  >;
}

export interface MetadataEventRemoteState<
  TSnapshot extends MetadataSnapshot,
  TEvent extends MetadataEvent,
> {
  readonly result: MetadataEventResult<TSnapshot, TEvent>;
  readonly replacement: boolean;
  readonly cursorFromServerSnapshot: boolean;
  readonly newEvents: readonly TEvent[];
}

export function createProjectEventSource(
  createClient: ChatDatabaseClientFactory,
) {
  const client = createClient(projectsContract);
  return {
    dataset: "project-event" as const,
    // Project rename reconciliation consumes the returned event IDs. Do not
    // compact those confirmations out of the result before the page sees them.
    createStores: createIdbProjectEventStores,
    async snapshot(signal: AbortSignal) {
      const response = await client.snapshot({ fetchOptions: { signal } });
      signal.throwIfAborted();
      if (response.status !== 200) {
        throw new ChatDatabaseHttpError(response.status);
      }
      if (!("url" in response.body)) {
        return response.body;
      }
      const archive = await fetchStartupResource(
        response.body.url,
        { resource: "snapshot", operation: "projects" },
        signal,
      );
      if (!archive.ok) {
        throw new ChatDatabaseHttpError(archive.status);
      }
      const snapshot = projectSnapshotArchiveSchema.parse(await archive.json());
      signal.throwIfAborted();
      return snapshot;
    },
    emptySnapshot() {
      return { projects: [], latestEventId: null, latestSeqId: 0 };
    },
    async snapshotFromFrontierUrl(
      frontier: SyncFrontierStream,
      signal: AbortSignal,
    ) {
      if (!frontier.url) {
        return { projects: [], latestEventId: null, latestSeqId: 0 };
      }
      const archive = await fetchStartupResource(
        frontier.url,
        { resource: "snapshot", operation: "projects" },
        signal,
      );
      if (!archive.ok) {
        throw new ChatDatabaseHttpError(archive.status);
      }
      const snapshot = projectSnapshotArchiveSchema.parse(await archive.json());
      signal.throwIfAborted();
      return snapshot;
    },
    async events(after: number | null, signal: AbortSignal) {
      const response = await client.events({
        extraHeaders: { [DEVICE_FIELDS_HEADER]: "1" },
        query: { sinceSeqId: after ?? 0 },
        fetchOptions: { signal },
      });
      if (response.status === 410) {
        return { expired: true as const };
      }
      if (response.status !== 200) {
        throw new ChatDatabaseHttpError(response.status);
      }
      return {
        expired: false as const,
        events: projectEventSchema.array().parse(response.body.events),
        hasMore: response.body.hasMore,
      };
    },
  };
}

export function createChatThreadEventSource(
  createClient: ChatDatabaseClientFactory,
) {
  const client = createClient(chatThreadsContract);
  async function fetchSnapshotPointer(signal: AbortSignal) {
    const response = await client.snapshot({ fetchOptions: { signal } });
    signal.throwIfAborted();
    if (response.status !== 200) {
      throw new ChatDatabaseHttpError(response.status);
    }
    return response.body;
  }
  async function readSnapshotBody(
    body: Awaited<ReturnType<typeof fetchSnapshotPointer>>,
    signal: AbortSignal,
  ) {
    if ("chatThreads" in body) {
      return body;
    }
    const archive = await fetchStartupResource(
      body.url,
      { resource: "snapshot", operation: "chat_threads" },
      signal,
    );
    if (!archive.ok) {
      throw new ChatDatabaseHttpError(archive.status);
    }
    const snapshot = chatThreadSnapshotArchiveSchema.parse(
      await archive.json(),
    );
    signal.throwIfAborted();
    return {
      chatThreads: snapshot.chatThreads,
      latestEventId: body.latestEventId,
      latestSeqId: body.latestSeqId,
    };
  }
  return {
    dataset: "chat-thread-event" as const,
    rebase: {
      threshold: CHAT_THREAD_EVENT_LOG_SNAPSHOT_REBASE_THRESHOLD,
      async snapshotIfNewer(afterSeqId: number, signal: AbortSignal) {
        const body = await fetchSnapshotPointer(signal);
        if (body.latestSeqId === null || body.latestSeqId <= afterSeqId) {
          return null;
        }
        return await readSnapshotBody(body, signal);
      },
    },
    createStores: createStrictIdbChatThreadEventStores,
    async snapshot(signal: AbortSignal) {
      return await readSnapshotBody(await fetchSnapshotPointer(signal), signal);
    },
    emptySnapshot() {
      return { chatThreads: [], latestEventId: null, latestSeqId: null };
    },
    async snapshotFromFrontierUrl(
      frontier: SyncFrontierStream,
      signal: AbortSignal,
    ) {
      if (!frontier.url) {
        return { chatThreads: [], latestEventId: null, latestSeqId: null };
      }
      const archive = await fetchStartupResource(
        frontier.url,
        { resource: "snapshot", operation: "chat_threads" },
        signal,
      );
      if (!archive.ok) {
        throw new ChatDatabaseHttpError(archive.status);
      }
      const snapshot = chatThreadSnapshotArchiveSchema.parse(
        await archive.json(),
      );
      signal.throwIfAborted();
      return {
        chatThreads: snapshot.chatThreads,
        latestEventId: frontier.latestEventId ?? null,
        latestSeqId: frontier.throughSeq || null,
      };
    },
    async events(after: number | null, signal: AbortSignal) {
      const response = await client.events({
        extraHeaders: { [DEVICE_FIELDS_HEADER]: "1" },
        query: after === null ? {} : { sinceSeqId: after },
        fetchOptions: { signal },
      });
      if (response.status === 410) {
        return { expired: true as const };
      }
      if (response.status !== 200) {
        throw new ChatDatabaseHttpError(response.status);
      }
      return { expired: false as const, ...response.body };
    },
  };
}

export async function loadMetadataEventTail<
  TSnapshot extends MetadataSnapshot,
  TEvent extends MetadataEvent,
>(
  source: MetadataEventSource<TSnapshot, TEvent>,
  initial: MetadataEventRemoteState<TSnapshot, TEvent>,
  signal: AbortSignal,
): Promise<MetadataEventRemoteState<TSnapshot, TEvent>> {
  let state = initial;
  let hasMore = true;
  while (hasMore) {
    signal.throwIfAborted();
    const cursor = metadataEventCursor(state.result);
    const page = await source.events(cursor, signal);
    signal.throwIfAborted();
    if (page.expired) {
      if (state.cursorFromServerSnapshot) {
        throw new Error(
          `${source.dataset} cursor expired immediately after a server snapshot`,
        );
      }
      state = {
        result: { snapshot: await source.snapshot(signal), events: [] },
        replacement: true,
        cursorFromServerSnapshot: true,
        newEvents: [],
      };
      continue;
    }
    const events = page.events.filter((event) => {
      return cursor === null || event.seqId > cursor;
    });
    if (page.hasMore && events.length === 0) {
      throw new Error(`${source.dataset} event cursor did not advance`);
    }
    if (events.length > 0) {
      state = {
        result: {
          snapshot: state.result.snapshot,
          events: [...state.result.events, ...events],
        },
        replacement: state.replacement,
        cursorFromServerSnapshot: false,
        newEvents: [...state.newEvents, ...events],
      };
    }
    hasMore = page.hasMore;
  }
  return state;
}
