import type { SyncFrontierStream } from "@okouai/api-contracts/contracts/sync-frontier";
import { chatThreadEventsContract } from "@okouai/api-contracts/client/chat-threads";
import {
  chatEventRowSchema,
  type ChatEventRow,
} from "@okouai/api-contracts/contracts/chat-event-rows";
import type { ChatEventCursor } from "@okouai/api-contracts/contracts/chat-event-schema-version";
import type {
  ClientRouter,
  InitClientArgs,
  InitClientReturn,
} from "@okouai/api-contracts/client/types";
import type { IDBPDatabase } from "idb";

import { fetchStartupResource } from "../../lib/resource-fetch.ts";
import { now } from "../../lib/time.ts";
import { createChatIdbOpener } from "../external/chat-idb-opener.ts";
import {
  createIdbDiagnosticsStore,
  type IndexedDbDiagnostics,
  type IndexedDbSnapshotMeasurement,
} from "../external/idb-diagnostics-store.ts";
import {
  createIdbEventRowStores,
  type ChatEventRowRange,
} from "../external/idb-event-row-store.ts";
import {
  metadataEventCursor,
  type MetadataEvent,
  type MetadataSnapshot,
  type MetadataEventResult,
} from "../external/idb-metadata-event-store.ts";
import { logger } from "../log.ts";
import { settle } from "../utils.ts";
import { ChatDatabaseHttpError } from "./http-error.ts";
import {
  createChatThreadEventSource,
  createProjectEventSource,
  loadMetadataEventTail,
  type MetadataEventSource,
  type MetadataEventRemoteState,
} from "./metadata-event-source.ts";
import type {
  ChatDatabaseDataKey,
  ChatDatabaseIdentity,
  ChatDatabaseQuery,
  ChatDatabaseQueryResult,
  ChatEventDataKey,
} from "./types.ts";

type ChatDatabaseContractClient<TContract extends ClientRouter> =
  InitClientReturn<TContract, InitClientArgs>;

export type ChatDatabaseClientFactory = <T extends ClientRouter>(
  contract: T,
) => ChatDatabaseContractClient<T>;

const CHAT_EVENT_ROWS_PAGE_LIMIT = 50;
const THREAD_START_SEQ_ID = 0;
const L = logger("ChatDatabase");

function chatEventRowsQuery(cursor: ChatEventCursor) {
  return cursor.lastEventId === null
    ? {
        sinceSeqId: cursor.lastSeqId,
        limit: CHAT_EVENT_ROWS_PAGE_LIMIT,
      }
    : {
        sinceSeqId: cursor.lastSeqId,
        sinceEventId: cursor.lastEventId,
        limit: CHAT_EVENT_ROWS_PAGE_LIMIT,
      };
}

type ChatEventContractClient = ChatDatabaseContractClient<
  typeof chatThreadEventsContract
>;

interface ChatEventRemoteState {
  readonly remoteRows: readonly ChatEventRow[];
  readonly cursor: ChatEventCursor;
  readonly cursorFromServer: boolean;
  readonly replacedCache: boolean;
}

interface ChatEventRemoteContext {
  readonly client: ChatEventContractClient;
  readonly dataKey: ChatEventDataKey;
}

type PendingChatEventSyncTarget = number | "unconditional";

type ChatEventSyncRunner = (
  dataKey: ChatEventDataKey,
  signal: AbortSignal,
) => Promise<readonly ChatEventRow[]>;

interface ChatDatabaseEntry {
  readonly promise: Promise<IDBPDatabase>;
  database: IDBPDatabase | null;
  invalidated: boolean;
}

interface ChatEventBatchWrite {
  readonly threadId: string;
  readonly rows: readonly ChatEventRow[];
  readonly cursor: ChatEventCursor;
}

interface ChatDatabaseRuntimeOptions {
  readonly identity: ChatDatabaseIdentity;
  readonly onVersionChange: () => void;
  readonly createContractClient: ChatDatabaseClientFactory;
}

function dataKeyDiagnosticDetails(
  dataKey: ChatDatabaseDataKey,
  identity: ChatDatabaseIdentity,
): {
  readonly dataset: ChatDatabaseDataKey["kind"];
  readonly orgId: string;
  readonly userId: string;
} {
  return {
    dataset: dataKey.kind,
    orgId: identity.orgId,
    userId: identity.userId,
  };
}

function isIndexedDbUnavailable(error: unknown): boolean {
  return (
    error instanceof DOMException &&
    [
      "AbortError",
      "InvalidStateError",
      "NotAllowedError",
      "NotReadableError",
      "QuotaExceededError",
      "SecurityError",
      "UnknownError",
      "VersionError",
    ].includes(error.name)
  );
}

function logDataKeyError(
  dataKey: ChatDatabaseDataKey,
  identity: ChatDatabaseIdentity,
  operation: string,
  error: unknown,
): void {
  L.debug(operation, { ...dataKeyDiagnosticDetails(dataKey, identity), error });
}

function mergeChatEventRows(
  rowSets: readonly (readonly ChatEventRow[])[],
): ChatEventRow[] {
  const byId = new Map<string, ChatEventRow>();
  for (const rows of rowSets) {
    for (const row of rows) {
      byId.set(row.id, row);
    }
  }
  return Array.from(byId.values()).sort((left, right) => {
    return left.seqId - right.seqId;
  });
}

function requireChatEventCursor(
  cursors: ReadonlyMap<string, ChatEventCursor>,
  threadId: string,
): ChatEventCursor {
  const cursor = cursors.get(threadId);
  if (!cursor) {
    throw new Error("ChatEvent catch-up cursor is missing");
  }
  return cursor;
}

export class ChatDatabaseRuntime {
  private readonly identity: ChatDatabaseIdentity;
  private databaseEntry: ChatDatabaseEntry | null = null;
  private readonly pendingChatEventSyncTargets = new Map<
    string,
    PendingChatEventSyncTarget
  >();
  private readonly rebaseThresholdByDataset = new Map<
    MetadataEventSource<MetadataSnapshot, MetadataEvent>["dataset"],
    number
  >();
  private readonly onVersionChange: () => void;
  private readonly createContractClient: ChatDatabaseClientFactory;

  constructor(
    options: ChatDatabaseRuntimeOptions,
    private readonly rootSignal: AbortSignal,
  ) {
    const { identity, onVersionChange, createContractClient } = options;
    this.onVersionChange = onVersionChange;
    this.createContractClient = createContractClient;
    this.identity = {
      userId: identity.userId,
      orgId: identity.orgId,
    };
    rootSignal.addEventListener(
      "abort",
      () => {
        L.debug("runtime.abort", {
          orgId: this.identity.orgId,
          userId: this.identity.userId,
        });
        this.databaseEntry?.database?.close();
        this.databaseEntry = null;
        this.pendingChatEventSyncTargets.clear();
        this.rebaseThresholdByDataset.clear();
      },
      { once: true },
    );
  }

  async query<TKey extends ChatDatabaseDataKey>(
    query: ChatDatabaseQuery<TKey>,
    signal: AbortSignal,
    syncChatEvents: ChatEventSyncRunner,
  ): Promise<ChatDatabaseQueryResult<TKey>> {
    const effectiveSignal = AbortSignal.any([this.rootSignal, signal]);
    effectiveSignal.throwIfAborted();
    const { dataKey } = query;
    const startedAt = now();
    const result = await this.queryData(query, effectiveSignal, syncChatEvents);
    effectiveSignal.throwIfAborted();
    L.debug("query.finish", {
      ...dataKeyDiagnosticDetails(dataKey, this.identity),
      durationMs: now() - startedAt,
    });
    return result;
  }

  async readCachedChatEvent(threadId: string, eventId: string) {
    const [row] = await this.readChatEventCache(
      { kind: "chat-event", threadId },
      { eventId },
      this.rootSignal,
    );
    return row;
  }

  async getIndexedDbDiagnostics(): Promise<IndexedDbDiagnostics> {
    const effectiveSignal = this.rootSignal;
    effectiveSignal.throwIfAborted();
    return await this.runIndexedDbOperation(
      createIdbDiagnosticsStore,
      (store) => {
        return store.read(effectiveSignal);
      },
      effectiveSignal,
    );
  }

  async measureIndexedDbSnapshot(
    signal: AbortSignal,
  ): Promise<IndexedDbSnapshotMeasurement | null> {
    const effectiveSignal = AbortSignal.any([this.rootSignal, signal]);
    effectiveSignal.throwIfAborted();
    return await this.runIndexedDbOperation(
      createIdbDiagnosticsStore,
      (store) => {
        return store.measureSnapshot(effectiveSignal);
      },
      effectiveSignal,
    );
  }

  async catchUpChatEvents(
    requestedThreadIds: readonly string[],
    signal: AbortSignal,
  ): Promise<readonly string[]> {
    const effectiveSignal = AbortSignal.any([this.rootSignal, signal]);
    effectiveSignal.throwIfAborted();
    const threadIds = [...new Set(requestedThreadIds)];
    if (threadIds.length === 0) {
      return [];
    }
    const cachedCursors = await this.runIndexedDbOperation(
      createIdbEventRowStores,
      (stores) => {
        return stores.readStore.readCursors(threadIds, effectiveSignal);
      },
      effectiveSignal,
    );
    effectiveSignal.throwIfAborted();
    const cursors = new Map<string, ChatEventCursor>(
      threadIds.map((threadId) => {
        const cursor: ChatEventCursor = cachedCursors.get(threadId) ?? {
          lastEventId: null,
          lastSeqId: THREAD_START_SEQ_ID,
        };
        return [threadId, cursor] as const;
      }),
    );

    const client = this.createContractClient(chatThreadEventsContract);
    const response = await client.catchUp({
      body: threadIds.map((threadId) => {
        return [threadId, requireChatEventCursor(cursors, threadId).lastSeqId];
      }),
      fetchOptions: { signal: effectiveSignal },
    });
    effectiveSignal.throwIfAborted();
    if (response.status !== 200) {
      throw new ChatDatabaseHttpError(response.status);
    }
    this.assertChatEventCatchUpPartition(
      threadIds,
      cursors,
      response.body.events,
      response.body.notFoundThreads,
    );

    const writes: ChatEventBatchWrite[] = Object.entries(
      response.body.events,
    ).flatMap(([threadId, rows]) => {
      const last = rows.at(-1);
      return last === undefined
        ? []
        : [
            {
              threadId,
              rows,
              cursor: { lastEventId: last.id, lastSeqId: last.seqId },
            },
          ];
    });
    await this.persistChatEventBatch(writes, effectiveSignal);
    const rebuiltThreadIds: string[] = [];
    for (const threadId of response.body.notFoundThreads) {
      effectiveSignal.throwIfAborted();
      const rebuilt = await this.replaceChatEventsFromSnapshot(
        client,
        { kind: "chat-event", threadId },
        effectiveSignal,
      );
      if (rebuilt) {
        rebuiltThreadIds.push(threadId);
      }
    }
    return [
      ...writes.map(({ threadId }) => {
        return threadId;
      }),
      ...rebuiltThreadIds,
    ];
  }

  private assertChatEventCatchUpPartition(
    threadIds: readonly string[],
    cursors: ReadonlyMap<string, ChatEventCursor>,
    events: Readonly<Record<string, readonly ChatEventRow[]>>,
    notFoundThreads: readonly string[],
  ): void {
    const requested = new Set(threadIds);
    const notFound = new Set(notFoundThreads);
    if (notFound.size !== notFoundThreads.length) {
      throw new Error("ChatEvent catch-up returned duplicate missing threads");
    }
    for (const threadId of notFound) {
      if (!requested.has(threadId)) {
        throw new Error(
          "ChatEvent catch-up returned an unknown missing thread",
        );
      }
    }
    for (const [threadId, rows] of Object.entries(events)) {
      if (!requested.has(threadId) || notFound.has(threadId)) {
        throw new Error(
          "ChatEvent catch-up returned an invalid event partition",
        );
      }
      let lastSeqId = requireChatEventCursor(cursors, threadId).lastSeqId;
      for (const row of rows) {
        if (row.chatThreadId !== threadId || row.seqId <= lastSeqId) {
          throw new Error("ChatEvent catch-up returned an invalid event tail");
        }
        lastSeqId = row.seqId;
      }
    }
    for (const threadId of requested) {
      if (!Object.hasOwn(events, threadId) && !notFound.has(threadId)) {
        throw new Error("ChatEvent catch-up response is incomplete");
      }
    }
  }

  private async persistChatEventBatch(
    writes: readonly ChatEventBatchWrite[],
    signal: AbortSignal,
  ): Promise<void> {
    if (writes.length === 0) {
      return;
    }
    await this.runIndexedDbOperation(
      createIdbEventRowStores,
      (stores) => {
        return stores.writeStore.upsertRowsAndCursors(writes, signal);
      },
      signal,
    );
    signal.throwIfAborted();
  }

  private async replaceChatEventsFromSnapshot(
    client: ChatEventContractClient,
    dataKey: ChatEventDataKey,
    signal: AbortSignal,
  ): Promise<boolean> {
    const snapshot = await this.fetchChatEventSnapshot(client, dataKey, signal);
    const state = await this.fetchChatEventRows(
      { client, dataKey },
      {
        remoteRows: snapshot.rows,
        cursor: snapshot.cursor,
        cursorFromServer: true,
        replacedCache: true,
      },
      signal,
    );
    return await this.persistChatEventRows(dataKey, state, signal);
  }

  private async queryData<TKey extends ChatDatabaseDataKey>(
    query: ChatDatabaseQuery<TKey>,
    signal: AbortSignal,
    syncChatEvents: ChatEventSyncRunner,
  ): Promise<ChatDatabaseQueryResult<TKey>> {
    const { dataKey } = query;
    if (dataKey.kind === "chat-event") {
      const result = await this.queryChatEvents(
        { ...query, dataKey },
        signal,
        syncChatEvents,
      );
      return result as ChatDatabaseQueryResult<TKey>;
    }
    if (dataKey.kind === "project-event") {
      return (await this.queryMetadataEvents(
        dataKey,
        query.consistency,
        createProjectEventSource(this.createContractClient),
        signal,
        "frontier" in query ? query.frontier : undefined,
      )) as ChatDatabaseQueryResult<TKey>;
    }
    const result = await this.queryMetadataEvents(
      dataKey,
      query.consistency,
      createChatThreadEventSource(this.createContractClient),
      signal,
      "frontier" in query ? query.frontier : undefined,
    );
    return result as ChatDatabaseQueryResult<TKey>;
  }

  private async queryChatEvents(
    query: ChatDatabaseQuery<ChatEventDataKey>,
    signal: AbortSignal,
    syncChatEvents: ChatEventSyncRunner,
  ): Promise<ChatEventRow[]> {
    if (query.consistency === "cache-only") {
      return await this.readChatEventCache(query.dataKey, query, signal);
    }
    const { dataKey } = query;
    this.recordChatEventSyncTarget(
      dataKey.threadId,
      "syncThroughSeqId" in query ? query.syncThroughSeqId : undefined,
    );
    // Readers can leave independently. The database owns the shared sync.
    const remoteRows = await syncChatEvents(dataKey, this.rootSignal);
    signal.throwIfAborted();
    const cached = await this.readChatEventCache(dataKey, query, signal);
    if ("runFromEventId" in query) {
      // Sync has persisted the new rows. Only the ordered cache read knows
      // where this run ends. Merging the full delta would cross that boundary.
      return cached;
    }
    const requestedRemoteRows = remoteRows.filter((row) => {
      return "eventId" in query
        ? row.id === query.eventId
        : query.afterSeqId === null || row.seqId > query.afterSeqId;
    });
    return mergeChatEventRows([cached, requestedRemoteRows]);
  }

  private recordChatEventSyncTarget(
    threadId: string,
    syncThroughSeqId: number | undefined,
  ): void {
    const existing = this.pendingChatEventSyncTargets.get(threadId);
    if (existing === "unconditional" || syncThroughSeqId === undefined) {
      this.pendingChatEventSyncTargets.set(threadId, "unconditional");
      return;
    }
    if (existing === undefined || syncThroughSeqId > existing) {
      this.pendingChatEventSyncTargets.set(threadId, syncThroughSeqId);
    }
  }

  private takeChatEventSyncTarget(threadId: string): number | undefined {
    const target = this.pendingChatEventSyncTargets.get(threadId);
    this.pendingChatEventSyncTargets.delete(threadId);
    return target === undefined || target === "unconditional"
      ? undefined
      : target;
  }

  async executeChatEventSyncRound(
    dataKey: ChatEventDataKey,
    signal: AbortSignal,
  ): Promise<readonly ChatEventRow[]> {
    const syncThroughSeqId = this.takeChatEventSyncTarget(dataKey.threadId);
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const cachedCursorResult = await settle(
      this.runIndexedDbOperation(
        createIdbEventRowStores,
        (stores) => {
          return stores.readStore.readCursor(dataKey.threadId, signal);
        },
        signal,
      ),
      signal,
    );
    const cachedCursor = cachedCursorResult.ok
      ? cachedCursorResult.value
      : null;
    if (!cachedCursorResult.ok) {
      logDataKeyError(
        dataKey,
        this.identity,
        "indexeddb.chat-event-cursor.read.error",
        cachedCursorResult.error,
      );
    }

    if (
      syncThroughSeqId !== undefined &&
      cachedCursor !== null &&
      cachedCursor.lastSeqId >= syncThroughSeqId
    ) {
      L.debug("chat-event.sync.skip-watermark", {
        ...dataKeyDiagnosticDetails(dataKey, this.identity),
        cachedSeqId: cachedCursor.lastSeqId,
        syncThroughSeqId,
      });
      return [];
    }

    const client = this.createContractClient(chatThreadEventsContract);

    let state: ChatEventRemoteState = {
      remoteRows: [],
      cursor: cachedCursor ?? {
        lastEventId: null,
        lastSeqId: THREAD_START_SEQ_ID,
      },
      cursorFromServer: false,
      replacedCache: false,
    };

    if (cachedCursor === null || !cachedCursorResult.ok) {
      const snapshot = await this.fetchChatEventSnapshot(
        client,
        dataKey,
        signal,
      );
      state = {
        remoteRows: snapshot.rows,
        cursor: snapshot.cursor,
        cursorFromServer: true,
        replacedCache: true,
      };
    }
    state = await this.fetchChatEventRows({ client, dataKey }, state, signal);
    await this.persistChatEventRows(dataKey, state, signal);
    return state.remoteRows;
  }

  private async persistChatEventRows(
    dataKey: ChatEventDataKey,
    state: ChatEventRemoteState,
    signal: AbortSignal,
  ): Promise<boolean> {
    if (!state.replacedCache && state.remoteRows.length === 0) {
      return false;
    }
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const written = await settle(
      this.runIndexedDbOperation(
        createIdbEventRowStores,
        (stores) => {
          return state.replacedCache
            ? stores.writeStore.replaceRowsAndCursor(
                dataKey.threadId,
                state.remoteRows,
                state.cursor,
                signal,
              )
            : stores.writeStore.upsertRowsAndCursor(
                dataKey.threadId,
                state.remoteRows,
                state.cursor,
                signal,
              );
        },
        signal,
      ),
      signal,
    );
    if (!written.ok) {
      logDataKeyError(
        dataKey,
        this.identity,
        "indexeddb.chat-event.write.error",
        written.error,
      );
      return false;
    }
    return true;
  }

  private async fetchChatEventRows(
    context: ChatEventRemoteContext,
    initialState: ChatEventRemoteState,
    signal: AbortSignal,
  ): Promise<ChatEventRemoteState> {
    const { client, dataKey } = context;
    let remoteRows = [...initialState.remoteRows];
    let cursor = initialState.cursor;
    let cursorFromServer = initialState.cursorFromServer;
    let replacedCache = initialState.replacedCache;
    let loadNextPage = true;
    while (loadNextPage) {
      const page = await client.rows({
        params: { threadId: dataKey.threadId },
        query: chatEventRowsQuery(cursor),
        fetchOptions: { signal },
      });
      signal.throwIfAborted();
      if (page.status === 410) {
        if (cursorFromServer) {
          throw new Error(
            "ChatEvent cursor expired immediately after a server snapshot",
          );
        }
        const snapshot = await this.fetchChatEventSnapshot(
          client,
          dataKey,
          signal,
        );
        remoteRows = [...snapshot.rows];
        cursor = snapshot.cursor;
        cursorFromServer = true;
        replacedCache = true;
        continue;
      }
      if (page.status !== 200) {
        throw new ChatDatabaseHttpError(page.status);
      }
      const pageRows = page.body.rows.map((row) => {
        return chatEventRowSchema.parse(row);
      });
      remoteRows = mergeChatEventRows([remoteRows, pageRows]);
      cursor = page.body.cursor;
      loadNextPage = page.body.hasMore;
    }
    return {
      remoteRows,
      cursor,
      cursorFromServer,
      replacedCache,
    };
  }

  private async fetchChatEventSnapshot(
    client: ChatEventContractClient,
    dataKey: ChatEventDataKey,
    signal: AbortSignal,
  ): Promise<{
    readonly rows: readonly ChatEventRow[];
    readonly cursor: ChatEventCursor;
  }> {
    const snapshot = await client.snapshot({
      params: { threadId: dataKey.threadId },
      fetchOptions: { signal },
    });
    signal.throwIfAborted();
    if (snapshot.status === 404) {
      if (snapshot.body.error.code !== "CHAT_EVENT_SNAPSHOT_NOT_FOUND") {
        throw new ChatDatabaseHttpError(snapshot.status);
      }
      return {
        rows: [],
        cursor: { lastEventId: null, lastSeqId: THREAD_START_SEQ_ID },
      };
    }
    if (snapshot.status !== 200) {
      throw new ChatDatabaseHttpError(snapshot.status);
    }
    const response = await fetchStartupResource(
      snapshot.body.url,
      { resource: "snapshot", operation: "chat_events" },
      signal,
    );
    if (!response.ok) {
      throw new ChatDatabaseHttpError(response.status);
    }
    const text = await response.text();
    signal.throwIfAborted();
    if (text.length > 0 && !text.endsWith("\n")) {
      throw new Error("ChatEvent snapshot must be newline-delimited JSON");
    }
    const rows =
      text.length === 0
        ? []
        : text
            .slice(0, -1)
            .split("\n")
            .map((line) => {
              const parsed: unknown = JSON.parse(line);
              return chatEventRowSchema.parse(parsed);
            });
    return {
      rows,
      cursor:
        snapshot.body.lastEventId === null
          ? { lastEventId: null, lastSeqId: THREAD_START_SEQ_ID }
          : {
              lastEventId: snapshot.body.lastEventId,
              lastSeqId: snapshot.body.lastSeqId,
            },
    };
  }

  private async resolveInitialMetadataState<
    TSnapshot extends MetadataSnapshot,
    TEvent extends MetadataEvent,
  >(
    cached: MetadataEventResult<TSnapshot, TEvent>,
    hasValidCache: boolean,
    source: MetadataEventSource<TSnapshot, TEvent>,
    frontier: SyncFrontierStream | undefined,
    signal: AbortSignal,
  ): Promise<{
    readonly state: MetadataEventRemoteState<TSnapshot, TEvent>;
    readonly needsTail: boolean;
  }> {
    const asReplacement = (
      snapshot: TSnapshot,
      needsTail: boolean,
    ): {
      readonly state: MetadataEventRemoteState<TSnapshot, TEvent>;
      readonly needsTail: boolean;
    } => {
      return {
        state: {
          result: { snapshot, events: [] },
          replacement: true,
          cursorFromServerSnapshot: true,
          newEvents: [],
        },
        needsTail,
      };
    };
    if (frontier?.action === "snapshot") {
      if (frontier.url) {
        return asReplacement(
          await source.snapshotFromFrontierUrl(frontier, signal),
          frontier.hasTail !== false,
        );
      }
      if (frontier.hasTail === false) {
        return asReplacement(source.emptySnapshot(), false);
      }
      return asReplacement(await source.snapshot(signal), true);
    }
    if (!hasValidCache) {
      if (frontier?.action === "delta" && cached.snapshot !== null) {
        return {
          state: {
            result: cached,
            replacement: false,
            cursorFromServerSnapshot: false,
            newEvents: [],
          },
          needsTail: true,
        };
      }
      return asReplacement(await source.snapshot(signal), true);
    }
    return {
      state: {
        result: cached,
        replacement: false,
        cursorFromServerSnapshot: false,
        newEvents: [],
      },
      needsTail: true,
    };
  }

  private async queryMetadataEvents<
    TSnapshot extends MetadataSnapshot,
    TEvent extends MetadataEvent,
  >(
    dataKey: ChatDatabaseDataKey,
    consistency: "cache-only" | "catch-up",
    source: MetadataEventSource<TSnapshot, TEvent>,
    signal: AbortSignal,
    frontier?: SyncFrontierStream,
  ): Promise<MetadataEventResult<TSnapshot, TEvent>> {
    const cached = await this.readMetadataEventCache(dataKey, source, signal);
    if (consistency === "cache-only") {
      return cached.result;
    }
    const hasCachedSnapshot =
      cached.result.snapshot !== null && !cached.degraded;
    if (frontier?.action === "upToDate" && hasCachedSnapshot) {
      return cached.result;
    }
    const hasValidCache =
      hasCachedSnapshot && metadataEventCursor(cached.result) !== null;
    const initial = await this.resolveInitialMetadataState(
      cached.result,
      hasValidCache,
      source,
      frontier,
      signal,
    );
    let state = initial.needsTail
      ? await loadMetadataEventTail(source, initial.state, signal)
      : initial.state;
    state = await this.maybeRebaseMetadataEventSnapshot(source, state, signal);
    if (!state.replacement && state.newEvents.length === 0) {
      return state.result;
    }
    const snapshot = state.result.snapshot;
    if (!snapshot) {
      throw new Error(`${source.dataset} synchronization requires a snapshot`);
    }
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const written = await settle(
      this.runIndexedDbOperation(
        source.createStores,
        async (stores) => {
          await stores.write(
            snapshot,
            state.replacement ? state.result.events : state.newEvents,
            state.replacement,
            signal,
          );
          return await stores.read(signal);
        },
        signal,
      ),
      signal,
    );
    if (!written.ok) {
      if (!isIndexedDbUnavailable(written.error)) {
        throw written.error;
      }
      logDataKeyError(
        dataKey,
        this.identity,
        "indexeddb.metadata-event.write.error",
        written.error,
      );
      return state.result;
    }
    return (metadataEventCursor(written.value) ?? 0) >
      (metadataEventCursor(state.result) ?? 0)
      ? written.value
      : state.result;
  }

  private async maybeRebaseMetadataEventSnapshot<
    TSnapshot extends MetadataSnapshot,
    TEvent extends MetadataEvent,
  >(
    source: MetadataEventSource<TSnapshot, TEvent>,
    state: MetadataEventRemoteState<TSnapshot, TEvent>,
    signal: AbortSignal,
  ): Promise<MetadataEventRemoteState<TSnapshot, TEvent>> {
    if (state.replacement) {
      this.rebaseThresholdByDataset.delete(source.dataset);
      return state;
    }
    const { rebase } = source;
    if (!rebase) {
      return state;
    }
    const threshold =
      this.rebaseThresholdByDataset.get(source.dataset) ?? rebase.threshold;
    if (state.result.events.length <= threshold) {
      return state;
    }
    const currentSnapshotSeqId = state.result.snapshot?.latestSeqId ?? 0;
    const snapshot = await rebase.snapshotIfNewer(currentSnapshotSeqId, signal);
    signal.throwIfAborted();
    if (snapshot === null) {
      this.rebaseThresholdByDataset.set(
        source.dataset,
        state.result.events.length + rebase.threshold,
      );
      return state;
    }
    this.rebaseThresholdByDataset.delete(source.dataset);
    return await loadMetadataEventTail(
      source,
      {
        result: { snapshot, events: [] },
        replacement: true,
        cursorFromServerSnapshot: true,
        newEvents: [],
      },
      signal,
    );
  }

  private async readChatEventCache(
    dataKey: ChatEventDataKey,
    range: ChatEventRowRange,
    signal: AbortSignal,
  ): Promise<ChatEventRow[]> {
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const result = await settle(
      this.runIndexedDbOperation(
        createIdbEventRowStores,
        (stores) => {
          return stores.readStore.readRows(dataKey.threadId, range, signal);
        },
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      logDataKeyError(
        dataKey,
        this.identity,
        "indexeddb.chat-event.read.error",
        result.error,
      );
      return [];
    }
    return result.value;
  }

  private async readMetadataEventCache<
    TSnapshot extends MetadataSnapshot,
    TEvent extends MetadataEvent,
  >(
    dataKey: ChatDatabaseDataKey,
    source: MetadataEventSource<TSnapshot, TEvent>,
    signal: AbortSignal,
  ): Promise<{
    readonly result: MetadataEventResult<TSnapshot, TEvent>;
    readonly degraded: boolean;
  }> {
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const result = await settle(
      this.runIndexedDbOperation(
        source.createStores,
        (stores) => {
          return stores.read(signal);
        },
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      // Storage availability is optional; malformed persisted data and
      // programming errors must not masquerade as an empty cache.
      if (!isIndexedDbUnavailable(result.error)) {
        throw result.error;
      }
      logDataKeyError(
        dataKey,
        this.identity,
        "indexeddb.metadata-event.read.error",
        result.error,
      );
      return { result: { snapshot: null, events: [] }, degraded: true };
    }
    return { result: result.value, degraded: false };
  }

  private async runIndexedDbOperation<TStores, TResult>(
    createStores: (getDatabase: () => Promise<IDBPDatabase>) => TStores,
    operation: (stores: TStores) => Promise<TResult>,
    signal: AbortSignal,
  ): Promise<TResult> {
    const run = (database: IDBPDatabase): Promise<TResult> => {
      return operation(
        createStores(() => {
          return Promise.resolve(database);
        }),
      );
    };
    const database = await this.getDatabaseConnection(signal);
    return await run(database);
  }

  private async getDatabaseConnection(
    signal: AbortSignal,
  ): Promise<IDBPDatabase> {
    let entry = this.databaseEntry;
    if (!entry) {
      const opener = createChatIdbOpener({
        onVersionChange: () => {
          if (this.databaseEntry) {
            this.databaseEntry.invalidated = true;
          }
          this.onVersionChange();
        },
      });
      const nextEntry: ChatDatabaseEntry = {
        promise: opener.openChatIdb(this.identity.userId, this.identity.orgId),
        database: null,
        invalidated: false,
      };
      entry = nextEntry;
      this.databaseEntry = entry;
    }
    if (entry.invalidated) {
      throw new DOMException(
        "Chat IndexedDB version changed; reload is required",
        "InvalidStateError",
      );
    }
    const database = await entry.promise;
    entry.database ??= database;
    // Opening IndexedDB cannot be aborted. Adopt its connection before a
    // query cancellation, and close a late open if the runtime already ended.
    if (this.rootSignal.aborted) {
      database.close();
      this.rootSignal.throwIfAborted();
    }
    signal.throwIfAborted();
    if (entry.invalidated) {
      throw new DOMException(
        "Chat IndexedDB version changed; reload is required",
        "InvalidStateError",
      );
    }
    return database;
  }
}
