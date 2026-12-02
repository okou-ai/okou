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

import { fetchResource } from "../../lib/resource-fetch.ts";
import { captureSentryLogError, sentryLogContext } from "../../lib/sentry.ts";
import { now } from "../../lib/time.ts";
import type { ApiClientFactory } from "../api-client.ts";
import { createChatIdbOpener } from "../external/chat-idb-opener.ts";
import {
  createIdbDiagnosticsStore,
  type IndexedDbDiagnostics,
  type IndexedDbSnapshotMeasurement,
} from "../external/idb-diagnostics-store.ts";
import { createIdbEventRowStores } from "../external/idb-event-row-store.ts";
import {
  metadataEventCursor,
  type MetadataEvent,
  type MetadataSnapshot,
  type MetadataEventResult,
} from "../external/idb-metadata-event-store.ts";
import { logger } from "../log.ts";
import {
  createDeferredPromise,
  detach,
  isAbortError,
  Reason,
  settle,
} from "../utils.ts";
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
  readonly needsColdStartTailConfirmation: boolean;
  readonly replacedCache: boolean;
}

interface ChatEventRemoteContext {
  readonly client: ChatEventContractClient;
  readonly dataKey: ChatEventDataKey;
}

interface ChatEventSyncRoundResult {
  readonly remoteRows: readonly ChatEventRow[];
  readonly reachedSeqId: number;
}

interface PendingThreadSync {
  unconditional: boolean;
  targetSeqId: number | null;
  readonly deferred: ReturnType<
    typeof createDeferredPromise<readonly ChatEventRow[]>
  >;
}

interface ActiveThreadSync {
  pending: PendingThreadSync | null;
}

async function awaitWithAbort<T>(
  promise: Promise<T>,
  signal: AbortSignal,
): Promise<T> {
  signal.throwIfAborted();
  const aborted = createDeferredPromise<never>({ rejection: "owner" }, signal);
  return await Promise.race([promise, aborted.promise]).finally(() => {
    if (!aborted.settled()) {
      aborted.reject(new DOMException("Wait settled", "AbortError"));
    }
  });
}

interface ChatDatabaseEntry {
  readonly promise: Promise<IDBPDatabase>;
  database: IDBPDatabase | null;
  invalidated: boolean;
}

interface ChatEventBatchWrite {
  readonly dataKey: ChatEventDataKey;
  readonly rows: readonly ChatEventRow[];
  readonly cursor: ChatEventCursor;
}

interface ChatDatabaseRuntimeOptions {
  readonly identity: ChatDatabaseIdentity;
  readonly onVersionChange: () => void;
  readonly createContractClient: ApiClientFactory;
}

class ChatThreadNotFoundError extends Error {
  constructor() {
    super("Chat thread not found");
    this.name = "ChatThreadNotFoundError";
  }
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

function reportDataKeyError(
  dataKey: ChatDatabaseDataKey,
  identity: ChatDatabaseIdentity,
  operation: string,
  error: unknown,
): void {
  logDataKeyError(dataKey, identity, operation, error);
  if (isAbortError(error)) {
    return;
  }
  const details = dataKeyDiagnosticDetails(dataKey, identity);
  const context = sentryLogContext({
    contexts: {
      chat_database: { org_id: identity.orgId },
      ...(error instanceof ChatDatabaseHttpError
        ? { response: { status_code: error.status } }
        : {}),
    },
    tags: {
      "chat_database.dataset": dataKey.kind,
      "chat_database.operation": operation,
    },
    user: { id: identity.userId },
  });
  captureSentryLogError("ChatDatabase", [operation, error, details, context]);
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
  private readonly inFlightChatEventSyncs = new Map<string, ActiveThreadSync>();
  private readonly onVersionChange: () => void;
  private readonly createContractClient: ApiClientFactory;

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
      },
      { once: true },
    );
  }

  async query<TKey extends ChatDatabaseDataKey>(
    query: ChatDatabaseQuery<TKey>,
    signal: AbortSignal,
  ): Promise<ChatDatabaseQueryResult<TKey>> {
    const effectiveSignal = AbortSignal.any([this.rootSignal, signal]);
    effectiveSignal.throwIfAborted();
    const { dataKey } = query;
    const startedAt = now();
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const result = await settle(
      this.queryData(query, effectiveSignal),
      effectiveSignal,
    );
    if (!result.ok) {
      reportDataKeyError(dataKey, this.identity, "query.error", result.error);
      throw result.error;
    }
    L.debug("query.finish", {
      ...dataKeyDiagnosticDetails(dataKey, this.identity),
      durationMs: now() - startedAt,
    });
    return result.value;
  }

  async getIndexedDbDiagnostics(
    signal: AbortSignal = this.rootSignal,
  ): Promise<IndexedDbDiagnostics> {
    const effectiveSignal =
      signal === this.rootSignal
        ? this.rootSignal
        : AbortSignal.any([this.rootSignal, signal]);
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
    const firstThreadId = threadIds[0];
    if (!firstThreadId) {
      throw new Error("ChatEvent catch-up requires a diagnostic data key");
    }
    const diagnosticDataKey: ChatEventDataKey = {
      kind: "chat-event",
      threadId: firstThreadId,
    };
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const cachedCursorsResult = await settle(
      this.runIndexedDbOperation(
        createIdbEventRowStores,
        (stores) => {
          return stores.readStore.readCursors(threadIds, effectiveSignal);
        },
        effectiveSignal,
      ),
      effectiveSignal,
    );
    if (!cachedCursorsResult.ok) {
      logDataKeyError(
        diagnosticDataKey,
        this.identity,
        "indexeddb.chat-event-cursors.read.error",
        cachedCursorsResult.error,
      );
    }
    const cachedCursors = cachedCursorsResult.ok
      ? cachedCursorsResult.value
      : new Map<string, ChatEventCursor>();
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
              dataKey: { kind: "chat-event", threadId },
              rows,
              cursor: { lastEventId: last.id, lastSeqId: last.seqId },
            },
          ];
    });
    const batchWritten = await this.persistChatEventBatch(
      writes,
      effectiveSignal,
    );
    const rebuiltThreadIds = await Promise.all(
      response.body.notFoundThreads.map(async (threadId) => {
        const dataKey: ChatEventDataKey = { kind: "chat-event", threadId };
        const rebuilt = await this.replaceChatEventsFromSnapshot(
          client,
          dataKey,
          effectiveSignal,
        );
        return rebuilt ? threadId : null;
      }),
    );
    return [
      ...(batchWritten
        ? writes.map(({ dataKey }) => {
            return dataKey.threadId;
          })
        : []),
      ...rebuiltThreadIds.filter((threadId) => {
        return threadId !== null;
      }),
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
  ): Promise<boolean> {
    if (writes.length === 0) {
      return true;
    }
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const written = await settle(
      this.runIndexedDbOperation(
        createIdbEventRowStores,
        (stores) => {
          return stores.writeStore.upsertRowsAndCursors(
            writes.map(({ dataKey, rows, cursor }) => {
              return { threadId: dataKey.threadId, rows, cursor };
            }),
            signal,
          );
        },
        signal,
      ),
      signal,
    );
    if (!written.ok) {
      const firstWrite = writes[0];
      if (!firstWrite) {
        throw new Error("ChatEvent batch write diagnostic is missing");
      }
      logDataKeyError(
        firstWrite.dataKey,
        this.identity,
        "indexeddb.chat-event-batch.write.error",
        written.error,
      );
      return false;
    }
    return true;
  }

  private async replaceChatEventsFromSnapshot(
    client: ChatEventContractClient,
    dataKey: ChatEventDataKey,
    signal: AbortSignal,
  ): Promise<boolean> {
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const snapshot = await settle(
      this.fetchChatEventSnapshot(client, dataKey, signal),
      signal,
    );
    if (!snapshot.ok) {
      if (snapshot.error instanceof ChatThreadNotFoundError) {
        return await this.clearChatEventCache(dataKey, signal);
      }
      throw snapshot.error;
    }
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const state = await settle(
      this.fetchChatEventRows(
        { client, dataKey },
        {
          remoteRows: snapshot.value.rows,
          cursor: snapshot.value.cursor,
          cursorFromServer: true,
          needsColdStartTailConfirmation: true,
          replacedCache: true,
        },
        signal,
      ),
      signal,
    );
    if (!state.ok) {
      if (
        state.error instanceof ChatDatabaseHttpError &&
        state.error.status === 404
      ) {
        return await this.clearChatEventCache(dataKey, signal);
      }
      throw state.error;
    }
    return await this.persistChatEventRows(dataKey, state.value, signal);
  }

  private async clearChatEventCache(
    dataKey: ChatEventDataKey,
    signal: AbortSignal,
  ): Promise<boolean> {
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const cleared = await settle(
      this.runIndexedDbOperation(
        createIdbEventRowStores,
        (stores) => {
          return stores.writeStore.clearThread(dataKey.threadId, signal);
        },
        signal,
      ),
      signal,
    );
    if (!cleared.ok) {
      logDataKeyError(
        dataKey,
        this.identity,
        "indexeddb.chat-event.clear.error",
        cleared.error,
      );
      return false;
    }
    return true;
  }

  private async queryData<TKey extends ChatDatabaseDataKey>(
    query: ChatDatabaseQuery<TKey>,
    signal: AbortSignal,
  ): Promise<ChatDatabaseQueryResult<TKey>> {
    const { dataKey } = query;
    if (dataKey.kind === "chat-event") {
      const result = await this.queryChatEvents(
        dataKey,
        query.afterSeqId,
        query.consistency,
        query.syncThroughSeqId,
        signal,
      );
      return result as ChatDatabaseQueryResult<TKey>;
    }
    if (dataKey.kind === "project-event") {
      return (await this.queryMetadataEvents(
        dataKey,
        query.consistency,
        createProjectEventSource(this.createContractClient),
        signal,
      )) as ChatDatabaseQueryResult<TKey>;
    }
    const result = await this.queryMetadataEvents(
      dataKey,
      query.consistency,
      createChatThreadEventSource(this.createContractClient),
      signal,
    );
    return result as ChatDatabaseQueryResult<TKey>;
  }

  private async queryChatEvents(
    dataKey: ChatEventDataKey,
    afterSeqId: number | null,
    consistency: ChatDatabaseQuery<ChatEventDataKey>["consistency"],
    syncThroughSeqId: number | undefined,
    signal: AbortSignal,
  ): Promise<ChatEventRow[]> {
    if (consistency === "cache-only") {
      return await this.readChatEventCache(dataKey, afterSeqId, signal);
    }
    const remoteRows = await this.syncChatEvents(
      dataKey,
      syncThroughSeqId,
      signal,
    );
    signal.throwIfAborted();
    const cached = await this.readChatEventCache(dataKey, afterSeqId, signal);
    const requestedRemoteRows = remoteRows.filter((row) => {
      return afterSeqId === null || row.seqId > afterSeqId;
    });
    return mergeChatEventRows([cached, requestedRemoteRows]);
  }

  private async syncChatEvents(
    dataKey: ChatEventDataKey,
    syncThroughSeqId: number | undefined,
    signal: AbortSignal,
  ): Promise<readonly ChatEventRow[]> {
    signal.throwIfAborted();
    const existing = this.inFlightChatEventSyncs.get(dataKey.threadId);
    if (existing !== undefined) {
      if (existing.pending === null) {
        existing.pending = {
          unconditional: syncThroughSeqId === undefined,
          targetSeqId: syncThroughSeqId ?? null,
          deferred: createDeferredPromise<readonly ChatEventRow[]>(
            { rejection: "owner" },
            this.rootSignal,
          ),
        };
      } else if (syncThroughSeqId === undefined) {
        existing.pending.unconditional = true;
      } else if (
        existing.pending.targetSeqId === null ||
        syncThroughSeqId > existing.pending.targetSeqId
      ) {
        existing.pending.targetSeqId = syncThroughSeqId;
      }
      return await awaitWithAbort(existing.pending.deferred.promise, signal);
    }

    const firstDeferred = createDeferredPromise<readonly ChatEventRow[]>(
      { rejection: "owner" },
      this.rootSignal,
    );
    const active: ActiveThreadSync = { pending: null };
    this.inFlightChatEventSyncs.set(dataKey.threadId, active);
    detach(
      this.driveChatEventSyncLoop(
        dataKey,
        syncThroughSeqId,
        firstDeferred,
        active,
      ),
      Reason.Daemon,
      "chat event single-flight sync",
    );
    return await awaitWithAbort(firstDeferred.promise, signal);
  }

  private async driveChatEventSyncLoop(
    dataKey: ChatEventDataKey,
    initialTargetSeqId: number | undefined,
    initialDeferred: ReturnType<
      typeof createDeferredPromise<readonly ChatEventRow[]>
    >,
    active: ActiveThreadSync,
  ): Promise<void> {
    const runLoop = async (): Promise<void> => {
      let current: {
        readonly targetSeqId: number | undefined;
        readonly deferred: ReturnType<
          typeof createDeferredPromise<readonly ChatEventRow[]>
        >;
      } | null = {
        targetSeqId: initialTargetSeqId,
        deferred: initialDeferred,
      };
      let accumulatedRows: readonly ChatEventRow[] = [];
      let reachedSeqId = THREAD_START_SEQ_ID;

      while (current !== null) {
        const [outcome] = await Promise.allSettled([
          this.executeChatEventSyncRound(
            dataKey,
            current.targetSeqId,
            this.rootSignal,
          ),
        ]);
        const roundSucceeded = outcome.status === "fulfilled";
        if (outcome.status === "fulfilled") {
          accumulatedRows = mergeChatEventRows([
            accumulatedRows,
            outcome.value.remoteRows,
          ]);
          reachedSeqId = Math.max(reachedSeqId, outcome.value.reachedSeqId);
          if (!current.deferred.settled()) {
            current.deferred.resolve(accumulatedRows);
          }
        } else {
          if (!current.deferred.settled()) {
            current.deferred.reject(outcome.reason);
          }
          if (this.rootSignal.aborted) {
            return;
          }
        }

        const next = active.pending;
        if (next === null) {
          current = null;
          continue;
        }
        active.pending = null;

        if (
          roundSucceeded &&
          !next.unconditional &&
          next.targetSeqId !== null &&
          reachedSeqId >= next.targetSeqId
        ) {
          if (!next.deferred.settled()) {
            next.deferred.resolve(accumulatedRows);
          }
          current = null;
          continue;
        }

        current = {
          targetSeqId: next.unconditional
            ? undefined
            : (next.targetSeqId ?? undefined),
          deferred: next.deferred,
        };
      }
    };

    await runLoop().finally(() => {
      if (active.pending !== null && !active.pending.deferred.settled()) {
        active.pending.deferred.reject(
          this.rootSignal.aborted
            ? this.rootSignal.reason
            : new DOMException("Chat event sync ended", "AbortError"),
        );
      }
      if (this.inFlightChatEventSyncs.get(dataKey.threadId) === active) {
        this.inFlightChatEventSyncs.delete(dataKey.threadId);
      }
    });
  }

  private async executeChatEventSyncRound(
    dataKey: ChatEventDataKey,
    syncThroughSeqId: number | undefined,
    signal: AbortSignal,
  ): Promise<ChatEventSyncRoundResult> {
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
      return {
        remoteRows: [],
        reachedSeqId: cachedCursor.lastSeqId,
      };
    }

    const client = this.createContractClient(chatThreadEventsContract);

    let state: ChatEventRemoteState = {
      remoteRows: [],
      cursor: cachedCursor ?? {
        lastEventId: null,
        lastSeqId: THREAD_START_SEQ_ID,
      },
      cursorFromServer: false,
      needsColdStartTailConfirmation: false,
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
        needsColdStartTailConfirmation: true,
        replacedCache: true,
      };
    }
    state = await this.fetchChatEventRows({ client, dataKey }, state, signal);
    await this.persistChatEventRows(dataKey, state, signal);
    return {
      remoteRows: state.remoteRows,
      reachedSeqId: state.cursor.lastSeqId,
    };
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
    let needsColdStartTailConfirmation =
      initialState.needsColdStartTailConfirmation;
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
        needsColdStartTailConfirmation = true;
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
      const confirmColdStartTail = needsColdStartTailConfirmation;
      needsColdStartTailConfirmation = false;
      loadNextPage = confirmColdStartTail || page.body.hasMore;
    }
    return {
      remoteRows,
      cursor,
      cursorFromServer,
      needsColdStartTailConfirmation,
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
        throw new ChatThreadNotFoundError();
      }
      return {
        rows: [],
        cursor: { lastEventId: null, lastSeqId: THREAD_START_SEQ_ID },
      };
    }
    if (snapshot.status !== 200) {
      throw new ChatDatabaseHttpError(snapshot.status);
    }
    const response = await fetchResource(snapshot.body.url, {}, signal);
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

  private async queryMetadataEvents<
    TSnapshot extends MetadataSnapshot,
    TEvent extends MetadataEvent,
  >(
    dataKey: ChatDatabaseDataKey,
    consistency: "cache-only" | "catch-up",
    source: MetadataEventSource<TSnapshot, TEvent>,
    signal: AbortSignal,
  ): Promise<MetadataEventResult<TSnapshot, TEvent>> {
    const cached = await this.readMetadataEventCache(dataKey, source, signal);
    if (consistency === "cache-only") {
      return cached.result;
    }
    let state: MetadataEventRemoteState<TSnapshot, TEvent> = {
      result: cached.result,
      replacement: false,
      cursorFromServerSnapshot: false,
      newEvents: [],
    };
    if (
      cached.result.snapshot === null ||
      metadataEventCursor(cached.result) === null ||
      cached.degraded
    ) {
      state = {
        result: { snapshot: await source.snapshot(signal), events: [] },
        replacement: true,
        cursorFromServerSnapshot: true,
        newEvents: [],
      };
    }
    state = await loadMetadataEventTail(source, state, signal);
    state = await this.maybeRebaseMetadataEventSnapshot(
      dataKey,
      source,
      state,
      signal,
    );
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
    dataKey: ChatDatabaseDataKey,
    source: MetadataEventSource<TSnapshot, TEvent>,
    state: MetadataEventRemoteState<TSnapshot, TEvent>,
    signal: AbortSignal,
  ): Promise<MetadataEventRemoteState<TSnapshot, TEvent>> {
    if (
      source.rebaseThreshold === null ||
      state.replacement ||
      state.result.events.length <= source.rebaseThreshold
    ) {
      return state;
    }
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const rebasedSnapshot = await settle(source.snapshot(signal), signal);
    if (!rebasedSnapshot.ok) {
      const error = rebasedSnapshot.error;
      if (!(error instanceof ChatDatabaseHttpError) || error.status < 500) {
        throw error;
      }
      // Compaction is optional: the synchronized tail is still authoritative.
      logDataKeyError(dataKey, this.identity, "snapshot-rebase.skip", error);
      return state;
    }
    return await loadMetadataEventTail(
      source,
      {
        result: { snapshot: rebasedSnapshot.value, events: [] },
        replacement: true,
        cursorFromServerSnapshot: true,
        newEvents: [],
      },
      signal,
    );
  }

  private async readChatEventCache(
    dataKey: ChatEventDataKey,
    afterSeqId: number | null,
    signal: AbortSignal,
  ): Promise<ChatEventRow[]> {
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const result = await settle(
      this.runIndexedDbOperation(
        createIdbEventRowStores,
        (stores) => {
          return stores.readStore.readRowsAfter(
            dataKey.threadId,
            afterSeqId,
            signal,
          );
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
    const connection = await this.getDatabaseConnection(signal);
    return await run(connection.database);
  }

  private async getDatabaseConnection(signal: AbortSignal): Promise<{
    readonly entry: ChatDatabaseEntry;
    readonly database: IDBPDatabase;
  }> {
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
    return { entry, database };
  }
}
