import { activeRoute$ } from "../active-route.ts";
import { apiClient$ } from "../api-client.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { rootSignal$ } from "../root-signal.ts";
import { pathParams$ } from "../route.ts";
import { queryChatThreadEventDatabase$ } from "../chat-database/signals.ts";
import { command, computed, state, type Command } from "ccstate";
import { chatThreadMetadataContract } from "@okouai/api-contracts/client/chat-threads";
import type {
  ChatThreadEvent,
  ChatThreadMetadata,
  ChatThreadSnapshotProjection,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { ModelSettings } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import {
  replayChatThreadEvents,
  type EventDrivenChatThread,
} from "@okouai/core/chat-thread-event-replay";
import { accept } from "../../lib/accept.ts";
import { nowDate } from "../../lib/time.ts";
import {
  type ChatThreadMetadataShortcutOutcome,
  captureChatThreadMetadataShortcut$,
} from "../../lib/posthog.ts";
import {
  resetSignal,
  createDeferredPromise,
  settle,
  withCleanup,
} from "../utils.ts";
import { i18n } from "../../i18n/index.ts";
import type { ChatThreadEventQueryResult } from "../chat-database/types.ts";
import type {
  ChatThreadEventView,
  OptimisticChatThreadEvent,
  OptimisticChatThreadEventInput,
} from "./chat-thread-event-types.ts";

interface ChatThreadEventData {
  readonly snapshot: readonly ChatThreadSnapshotProjection[];
  readonly events: readonly ChatThreadEvent[];
}

interface ChatThreadSnapshotData {
  readonly chatThreads: readonly ChatThreadSnapshotProjection[];
  readonly latestEventId: string | null;
  readonly latestSeqId: number | null;
}

interface ChatThreadEventState {
  readonly snapshot: ChatThreadSnapshotData | null;
  readonly events: readonly ChatThreadEvent[];
  readonly latestEventId: string | null;
  readonly latestSeqId: number | null;
}

export interface ThreadMeta {
  readonly id: string;
  readonly title: string | null;
  readonly pinnedAt: string | null;
  readonly archived: boolean;
  readonly muted: boolean;
  readonly selectedModel: string | null;
  readonly modelSettings: ModelSettings;
  readonly serviceTier: "priority" | "ultrafast" | null;
  readonly computerUseHostId: string | null;
  readonly cloudBrowserEnabled: boolean;
}

interface BootstrapThreadMetaEntry {
  readonly meta: ThreadMeta;
  readonly owner: object;
}

interface RetainedHiddenThread {
  /** The thread with every persisted event through `throughSeqId` applied. */
  readonly thread: ChatThreadSnapshotProjection;
  /** Null when no stream position is known, so every retained event applies. */
  readonly throughSeqId: number | null;
}

type CacheMissThreadMetaResolution =
  | { readonly source: "event-stream"; readonly meta: ThreadMeta | null }
  | {
      readonly source: "metadata";
      readonly meta: ThreadMeta;
      readonly hidden: boolean;
    };

type ThreadMetadataShortcutAttempt =
  | Extract<CacheMissThreadMetaResolution, { readonly source: "metadata" }>
  | { readonly source: "metadata-unavailable" };

type ThreadMetaResolutionPath =
  | "after-cache-hydration"
  | "canonical-event-stream"
  | "canonical-not-found"
  | "current-projection"
  | "metadata-shortcut";

interface ThreadMetaLookupResult {
  readonly cacheHydrationWaitMs?: number;
  readonly cacheMissResolutionMs?: number;
  readonly meta: ThreadMeta | null;
  readonly resolutionPath: ThreadMetaResolutionPath;
}

interface ThreadMetadataShortcutResponse {
  readonly metadata: ChatThreadMetadata | null;
  readonly outcome: Exclude<
    ChatThreadMetadataShortcutOutcome,
    "transport-failure"
  >;
}

const optimisticChatThreadEventsState$ = state<
  readonly OptimisticChatThreadEvent[]
>([]);
const chatThreadEventState$ = state<ChatThreadEventState>({
  snapshot: null,
  events: [],
  latestEventId: null,
  latestSeqId: null,
});
const bootstrapThreadMetaState$ = state<
  ReadonlyMap<string, BootstrapThreadMetaEntry>
>(new Map());
/**
 * Sidebar snapshots omit hidden threads, but a page can still open one by ID.
 * Every hidden thread this page has replayed or read from metadata stays its
 * own replay base, so a snapshot replacement neither drops it nor rolls back
 * the persisted edits already applied to it.
 */
const retainedHiddenThreadsState$ = state<
  ReadonlyMap<string, RetainedHiddenThread>
>(new Map());
const chatThreadEventSyncVersion$ = state(0);

const clearBootstrapThreadMeta$ = command(({ get, set }) => {
  set(bootstrapThreadMetaState$, new Map());
  set(chatThreadEventSyncVersion$, get(chatThreadEventSyncVersion$) + 1);
});

const registerBootstrapThreadMeta$ = command(
  (
    { get, set },
    meta: ThreadMeta,
    syncVersion: number,
    signal: AbortSignal,
  ): boolean => {
    signal.throwIfAborted();
    if (get(chatThreadEventSyncVersion$) !== syncVersion) {
      return false;
    }
    const owner = {};
    signal.addEventListener(
      "abort",
      () => {
        const current = get(bootstrapThreadMetaState$);
        if (current.get(meta.id)?.owner !== owner) {
          return;
        }
        const remaining = new Map(current);
        remaining.delete(meta.id);
        set(bootstrapThreadMetaState$, remaining);
      },
      { once: true },
    );
    const next = new Map(get(bootstrapThreadMetaState$));
    next.set(meta.id, { meta, owner });
    set(bootstrapThreadMetaState$, next);
    return true;
  },
);

// eslint-disable-next-line ccstate/no-computed-signal -- migrate this computed away from AbortSignal ownership
const initialChatThreadEventCacheHydrationDeferred$ = computed((get) => {
  return createDeferredPromise<void>(get(rootSignal$));
});

// eslint-disable-next-line ccstate/no-computed-signal -- migrate this computed away from AbortSignal ownership
const initialChatThreadEventCanonicalReadyDeferred$ = computed((get) => {
  return createDeferredPromise<void>(get(rootSignal$));
});

const initialChatThreadEventCacheHydrated$ = computed((get) => {
  return get(initialChatThreadEventCacheHydrationDeferred$).promise;
});

const optimisticChatThreadCreateIds$ = computed((get): ReadonlySet<string> => {
  return new Set(
    get(optimisticChatThreadEventsState$).flatMap((event) => {
      return event.kind === "created" ? [event.chatThreadId] : [];
    }),
  );
});

function filterUnsettledOptimisticChatThreadEvents(
  optimistic: readonly OptimisticChatThreadEvent[],
  persisted: ChatThreadEventData,
): OptimisticChatThreadEvent[] {
  if (optimistic.length === 0) {
    return [];
  }
  const persistedEventIds = new Set(
    persisted.events.map((event) => {
      return event.id;
    }),
  );
  // A persisted edit also settles earlier local edits of the same thread
  // field. Replay applies optimistic events last, so one that never persisted
  // would otherwise override the confirmed value that followed it.
  const settledThrough = new Map<string, number>();
  for (const [index, event] of optimistic.entries()) {
    const field = optimisticThreadField(event);
    if (field !== null && persistedEventIds.has(event.id)) {
      settledThrough.set(field, index);
    }
  }
  return optimistic.filter((event, index) => {
    if (persistedEventIds.has(event.id)) {
      return false;
    }
    const field = optimisticThreadField(event);
    return field === null || index > (settledThrough.get(field) ?? -1);
  });
}

/**
 * The thread field an event sets, keyed by thread. Activity touches, creation
 * and deletion return null because a later edit does not replace them.
 */
function optimisticThreadField(
  event: OptimisticChatThreadEvent,
): string | null {
  const field = threadFieldKind(event);
  return field === null ? null : `${event.chatThreadId}:${field}`;
}

function threadFieldKind(event: OptimisticChatThreadEvent): string | null {
  switch (event.kind) {
    case "renamed":
    case "project_updated":
    case "model_selection_updated":
    case "service_tier_updated":
    case "computer_use_host_updated": {
      return event.kind;
    }
    case "pinned":
    case "unpinned": {
      return "pinned";
    }
    case "archived":
    case "unarchived": {
      return "archived";
    }
    case "sort_touched": {
      if (event.hidden !== undefined) {
        return "hidden";
      }
      if (event.muted !== undefined) {
        return "muted";
      }
      return typeof event.pinOrder === "string" ? "pinOrder" : null;
    }
    case "created":
    case "deleted": {
      return null;
    }
  }
}

function replayWithRetainedHiddenThreads(
  snapshot: readonly ChatThreadSnapshotProjection[],
  events: readonly ChatThreadEventView[],
  retained: ReadonlyMap<string, RetainedHiddenThread>,
): EventDrivenChatThread[] {
  const snapshotIds = new Set(
    snapshot.map((thread) => {
      return thread.id;
    }),
  );
  // An older snapshot can still contain a hidden thread; it remains the base.
  const bases = [...retained.values()].filter(({ thread }) => {
    return !snapshotIds.has(thread.id);
  });
  if (bases.length === 0) {
    return replayChatThreadEvents(snapshot, events);
  }
  const appliedThrough = new Map(
    bases.map(({ thread, throughSeqId }) => {
      return [thread.id, throughSeqId] as const;
    }),
  );
  return replayChatThreadEvents(
    [
      ...snapshot,
      ...bases.map(({ thread }) => {
        return thread;
      }),
    ],
    events.filter((event) => {
      const throughSeqId = appliedThrough.get(event.chatThreadId) ?? null;
      // Optimistic events have no position and always apply.
      return (
        throughSeqId === null ||
        event.seqId === undefined ||
        event.seqId > throughSeqId
      );
    }),
  );
}

/** Folds the persisted state into every hidden thread it still contains. */
function retainHiddenThreads(
  state: ChatThreadEventState,
  retained: ReadonlyMap<string, RetainedHiddenThread>,
): ReadonlyMap<string, RetainedHiddenThread> {
  const next = new Map<string, RetainedHiddenThread>();
  for (const thread of replayWithRetainedHiddenThreads(
    state.snapshot?.chatThreads ?? [],
    state.events,
    retained,
  )) {
    if (thread.hidden) {
      next.set(thread.id, { thread, throughSeqId: state.latestSeqId });
    }
  }
  return next;
}

const applyPersistedChatThreadEventResult$ = command(
  (
    { get, set },
    result: ChatThreadEventQueryResult,
    signal: AbortSignal,
  ): void => {
    const lastEvent = result.events.at(-1);
    const state: ChatThreadEventState = {
      snapshot:
        result.snapshot === null
          ? null
          : {
              chatThreads: result.snapshot.chatThreads,
              latestEventId: result.snapshot.latestEventId,
              latestSeqId: result.snapshot.latestSeqId,
            },
      events: result.events,
      latestEventId: lastEvent?.id ?? result.snapshot?.latestEventId ?? null,
      latestSeqId: lastEvent?.seqId ?? result.snapshot?.latestSeqId ?? null,
    };
    set(
      retainedHiddenThreadsState$,
      retainHiddenThreads(state, get(retainedHiddenThreadsState$)),
    );
    set(chatThreadEventState$, state);
    set(reconcileOptimisticChatThreadEvents$, {
      snapshot: state.snapshot?.chatThreads ?? [],
      events: state.events,
    });
    set(syncCurrentChatThreadDocumentTitle$, signal);
  },
);

const hydrateChatThreadEventCache$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const cached = await set(
      queryChatThreadEventDatabase$,
      {
        dataKey: { kind: "chat-thread-event" },
        afterSeqId: null,
        consistency: "cache-only",
      },
      signal,
    );
    signal.throwIfAborted();
    set(applyPersistedChatThreadEventResult$, cached, signal);
    const hydration = get(initialChatThreadEventCacheHydrationDeferred$);
    if (!hydration.settled()) {
      hydration.resolve();
    }
  },
);

// Each caller runs its own catch-up: a mutation can commit after an older sync
// has already read its result, so sharing one in-flight refresh would serve a
// stale answer. Failure remains a rejection, never authoritative not-found.
export const catchUpChatThreadEventSource$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const currentSeqId = get(chatThreadEventState$).latestSeqId;
    const result = await set(
      queryChatThreadEventDatabase$,
      {
        dataKey: { kind: "chat-thread-event" },
        afterSeqId: currentSeqId,
        consistency: "catch-up",
      },
      signal,
    );
    signal.throwIfAborted();
    set(applyPersistedChatThreadEventResult$, result, signal);
    set(clearBootstrapThreadMeta$);
    const canonicalReady = get(initialChatThreadEventCanonicalReadyDeferred$);
    if (!canonicalReady.settled()) {
      canonicalReady.resolve();
    }
  },
);

export const initializeChatThreadEventSource$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    await set(hydrateChatThreadEventCache$, signal);
    await set(catchUpChatThreadEventSource$, signal);
  },
);

const chatThreadsSnapshot$ = computed((get) => {
  return get(chatThreadEventState$).snapshot?.chatThreads ?? [];
});

const allChatThreadsEvents$ = computed((get) => {
  const state = get(chatThreadEventState$);
  const persistedData: ChatThreadEventData = {
    snapshot: state.snapshot?.chatThreads ?? [],
    events: state.events,
  };
  const persisted = persistedData.events;
  const optimistic = filterUnsettledOptimisticChatThreadEvents(
    get(optimisticChatThreadEventsState$),
    persistedData,
  );
  return [...persisted, ...optimistic] satisfies ChatThreadEventView[];
});

// Hidden threads remain addressable; visibility only filters list consumers.
const allEventDrivenChatThreads$ = computed((get) => {
  return replayWithRetainedHiddenThreads(
    get(chatThreadsSnapshot$),
    get(allChatThreadsEvents$),
    get(retainedHiddenThreadsState$),
  );
});

export const eventDrivenChatThreads$ = computed((get) => {
  return get(allEventDrivenChatThreads$).filter((thread) => {
    return !thread.hidden;
  });
});

export function optimisticChatThreadCreateUnsettled(threadId: string) {
  return computed((get): boolean => {
    return get(optimisticChatThreadCreateIds$).has(threadId);
  });
}

const canonicalThreadMetaMap$ = computed((get) => {
  const metaById = new Map<string, ThreadMeta>();
  for (const thread of get(allEventDrivenChatThreads$)) {
    metaById.set(thread.id, {
      id: thread.id,
      title: thread.title,
      pinnedAt: thread.pinnedAt,
      archived: thread.archived,
      muted: thread.muted,
      selectedModel: thread.selectedModel,
      modelSettings: thread.modelSettings,
      serviceTier: thread.serviceTier,
      computerUseHostId: thread.computerUseHostId,
      cloudBrowserEnabled: thread.cloudBrowserEnabled,
    });
  }
  return metaById;
});

export const chatThreadMetaMap$ = computed((get) => {
  const metaById = new Map<string, ThreadMeta>();
  for (const { meta } of get(bootstrapThreadMetaState$).values()) {
    metaById.set(meta.id, meta);
  }
  for (const [threadId, meta] of get(canonicalThreadMetaMap$)) {
    metaById.set(threadId, meta);
  }
  return metaById;
});

export function threadMeta(threadId: string) {
  return computed((get): ThreadMeta | null => {
    return get(chatThreadMetaMap$).get(threadId) ?? null;
  });
}

/** Access changes invalidate Browser reads; only server responses authorize. */
export function threadComputerAccessVersion(threadId: string) {
  return computed((get): string | null => {
    const snapshot = get(chatThreadEventState$).snapshot;
    // A snapshot can confirm a grant without retaining its event. Only a
    // snapshot containing this thread supplies its authorization baseline.
    const baseline = snapshot?.chatThreads.some((thread) => {
      return thread.id === threadId;
    })
      ? `snapshot:${snapshot.latestSeqId ?? "empty"}`
      : null;
    let serverVersion = baseline;
    let optimisticVersion: string | null = null;
    for (const event of get(allChatThreadsEvents$)) {
      if (
        event.chatThreadId === threadId &&
        (event.kind === "computer_use_host_updated" || event.kind === "created")
      ) {
        if (event.seqId === undefined) {
          optimisticVersion = event.id;
        } else {
          // A server acknowledgement keeps the optimistic UUID. Its sequence
          // still revalidates a denial received before the grant committed.
          serverVersion = `${baseline ?? "initial"}:${event.id}:${event.seqId}`;
        }
      }
    }
    // A retained optimistic event cannot hide later canonical access changes.
    return optimisticVersion === null
      ? serverVersion
      : `${serverVersion ?? "initial"}:${optimisticVersion}:optimistic`;
  });
}

/** Metadata has no list order, and no list shows a hidden thread. */
const UNORDERED_HIDDEN_THREAD_TIME = new Date(0).toISOString();

const retainHiddenThreadMetadata$ = command(
  ({ get, set }, meta: ThreadMeta): void => {
    const retained = get(retainedHiddenThreadsState$);
    if (retained.has(meta.id)) {
      return;
    }
    const thread: ChatThreadSnapshotProjection = {
      ...meta,
      projectId: null,
      sortAt: UNORDERED_HIDDEN_THREAD_TIME,
      createdAt: UNORDERED_HIDDEN_THREAD_TIME,
      updatedAt: UNORDERED_HIDDEN_THREAD_TIME,
      pinOrder: null,
      hidden: true,
      renamedAt: null,
    };
    set(
      retainedHiddenThreadsState$,
      new Map(retained).set(meta.id, { thread, throughSeqId: null }),
    );
  },
);

function threadMetaFromMetadata(metadata: ChatThreadMetadata): ThreadMeta {
  return {
    id: metadata.id,
    title: metadata.title,
    pinnedAt: metadata.pinnedAt,
    archived: metadata.archived,
    muted: metadata.muted,
    selectedModel: metadata.selectedModel,
    modelSettings: metadata.modelSettings,
    serviceTier: metadata.serviceTier,
    computerUseHostId: metadata.computerUseHostId,
    cloudBrowserEnabled: metadata.cloudBrowserEnabled,
  };
}

const fetchThreadMetadataShortcut$ = command(
  async (
    { get },
    threadId: string,
    signal: AbortSignal,
  ): Promise<ThreadMetadataShortcutResponse> => {
    const client = get(apiClient$)(chatThreadMetadataContract);
    const result = await accept(
      client.get({
        params: { id: threadId },
        fetchOptions: { signal },
      }),
      [200, 404],
      signal,
      { showErrorToast: false },
    );
    if (result.status === 404) {
      return { metadata: null, outcome: "not-found" };
    }
    return { metadata: result.body, outcome: "hit" };
  },
);

const lookupEventStreamThreadMeta$ = command(
  async (
    { get },
    threadId: string,
    eventStreamReady: Promise<void>,
    signal: AbortSignal,
  ): Promise<CacheMissThreadMetaResolution> => {
    signal.throwIfAborted();
    await eventStreamReady;
    signal.throwIfAborted();
    return {
      source: "event-stream",
      meta: get(chatThreadMetaMap$).get(threadId) ?? null,
    };
  },
);

const attemptThreadMetadataShortcut$ = command(
  async (
    { set },
    threadId: string,
    signal: AbortSignal,
  ): Promise<ThreadMetadataShortcutAttempt> => {
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const result = await settle(
      set(fetchThreadMetadataShortcut$, threadId, signal),
      signal,
    );
    if (!result.ok) {
      set(captureChatThreadMetadataShortcut$, "transport-failure");
      return { source: "metadata-unavailable" };
    }
    set(captureChatThreadMetadataShortcut$, result.value.outcome);
    const { metadata } = result.value;
    if (metadata === null) {
      return { source: "metadata-unavailable" };
    }
    return {
      source: "metadata",
      meta: threadMetaFromMetadata(metadata),
      hidden: metadata.hidden === true,
    };
  },
);

async function resolveCacheMissThreadMetaAttempts(
  metadata: Promise<ThreadMetadataShortcutAttempt>,
  eventStream: Promise<CacheMissThreadMetaResolution>,
): Promise<CacheMissThreadMetaResolution> {
  const first = await Promise.race([metadata, eventStream]);
  if (first.source === "metadata-unavailable") {
    return await eventStream;
  }
  if (first.source === "metadata" || first.meta !== null) {
    return first;
  }
  // The event stream omits hidden threads, so its miss waits for metadata.
  const shortcut = await metadata;
  return shortcut.source === "metadata" ? shortcut : first;
}

function cacheMissResolutionPath(
  resolution: CacheMissThreadMetaResolution,
): ThreadMetaResolutionPath {
  if (resolution.meta === null) {
    return "canonical-not-found";
  }
  return resolution.source === "metadata"
    ? "metadata-shortcut"
    : "canonical-event-stream";
}

/** Construct one lookup graph for each requesting surface, including same-thread readers. */
export function createThreadMetaLookup(): Command<
  Promise<ThreadMetaLookupResult>,
  [string, AbortSignal]
> {
  const resetRace$ = resetSignal();
  const resolveCacheMissThreadMeta$ = command(
    async (
      { set },
      threadId: string,
      canonicalEventStreamReady: Promise<void>,
      signal: AbortSignal,
    ): Promise<CacheMissThreadMetaResolution> => {
      signal.throwIfAborted();
      const raceSignal = set(resetRace$, signal);
      const metadataShortcut = set(
        attemptThreadMetadataShortcut$,
        threadId,
        raceSignal,
      );
      const eventStream = set(
        lookupEventStreamThreadMeta$,
        threadId,
        canonicalEventStreamReady,
        raceSignal,
      );
      // eslint-disable-next-line ccstate/no-with-cleanup -- Legacy 20261022: existing withCleanup only; do not add new usages.
      return await withCleanup(
        resolveCacheMissThreadMetaAttempts(metadataShortcut, eventStream),
        () => {
          // A replaced or cancelled lookup must not reset a newer race.
          if (!raceSignal.aborted) {
            set(resetRace$);
          }
        },
      );
    },
  );

  return command(
    async (
      { get, set },
      threadId: string,
      signal: AbortSignal,
    ): Promise<ThreadMetaLookupResult> => {
      signal.throwIfAborted();
      let meta = get(chatThreadMetaMap$).get(threadId) ?? null;
      if (meta) {
        return { meta, resolutionPath: "current-projection" };
      }

      const cacheHydrationStartedAt = performance.now();
      await get(initialChatThreadEventCacheHydrated$);
      signal.throwIfAborted();
      const cacheHydrationWaitMs = Math.round(
        performance.now() - cacheHydrationStartedAt,
      );
      meta = get(chatThreadMetaMap$).get(threadId) ?? null;
      if (meta) {
        return {
          cacheHydrationWaitMs,
          meta,
          resolutionPath: "after-cache-hydration",
        };
      }

      const cacheMissResolutionStartedAt = performance.now();
      const initialCanonicalReady = get(
        initialChatThreadEventCanonicalReadyDeferred$,
      );
      // Refresh missing threads against the current canonical event source
      // after initial readiness. This reader owns its own refresh, so another
      // caller's cancellation can never finish it.
      const canonicalEventStreamReady = initialCanonicalReady.settled()
        ? set(catchUpChatThreadEventSource$, get(rootSignal$))
        : initialCanonicalReady.promise;
      const syncVersion = get(chatThreadEventSyncVersion$);
      const resolution = await set(
        resolveCacheMissThreadMeta$,
        threadId,
        canonicalEventStreamReady,
        signal,
      );
      signal.throwIfAborted();
      if (resolution.source === "metadata" && resolution.hidden) {
        // Catch-up cannot confirm a hidden thread, so it joins the replay base
        // instead of the bootstrap entries that each catch-up clears.
        set(retainHiddenThreadMetadata$, resolution.meta);
        meta = get(canonicalThreadMetaMap$).get(threadId) ?? null;
        return {
          cacheHydrationWaitMs,
          cacheMissResolutionMs: Math.round(
            performance.now() - cacheMissResolutionStartedAt,
          ),
          meta,
          resolutionPath: meta ? "metadata-shortcut" : "canonical-not-found",
        };
      }
      if (resolution.source === "metadata") {
        const registered = set(
          registerBootstrapThreadMeta$,
          resolution.meta,
          syncVersion,
          signal,
        );
        if (!registered) {
          meta = get(canonicalThreadMetaMap$).get(threadId) ?? null;
          return {
            cacheHydrationWaitMs,
            cacheMissResolutionMs: Math.round(
              performance.now() - cacheMissResolutionStartedAt,
            ),
            meta,
            resolutionPath: meta
              ? "canonical-event-stream"
              : "canonical-not-found",
          };
        }
      }
      return {
        cacheHydrationWaitMs,
        cacheMissResolutionMs: Math.round(
          performance.now() - cacheMissResolutionStartedAt,
        ),
        meta: resolution.meta,
        resolutionPath: cacheMissResolutionPath(resolution),
      };
    },
  );
}

/** Synchronize the active primary chat tab title after committed thread data changes. */
const syncCurrentChatThreadDocumentTitle$ = command(
  ({ get, set }, signal: AbortSignal) => {
    if (get(activeRoute$) !== "chat") {
      return;
    }
    const threadId = get(pathParams$)?.threadId;
    if (typeof threadId !== "string") {
      return;
    }
    const meta = get(threadMeta(threadId));
    signal.throwIfAborted();
    if (meta) {
      set(
        updateDocumentTitle$,
        meta.title ??
          i18n.t(($) => {
            return $.chat.newChat;
          }),
      );
    }
  },
);

export const registerOptimisticChatThreadEvent$ = command(
  ({ set }, input: OptimisticChatThreadEventInput) => {
    const event: OptimisticChatThreadEvent = {
      title: null,
      selectedModel: null,
      serviceTier: null,
      computerUseHostId: null,
      cloudBrowserEnabled: false,
      createdAt: nowDate().toISOString(),
      ...input,
    };
    set(optimisticChatThreadEventsState$, (events) => {
      if (
        events.some((existing) => {
          return existing.id === event.id;
        })
      ) {
        return events;
      }
      return [...events, event];
    });
  },
);

export const touchOptimisticChatThreadSort$ = command(
  (
    { set },
    args: {
      readonly id: string;
      readonly threadId: string;
      readonly createdAt: string;
    },
  ) => {
    set(registerOptimisticChatThreadEvent$, {
      id: args.id,
      kind: "sort_touched",
      chatThreadId: args.threadId,
      createdAt: args.createdAt,
    });
  },
);

const reconcileOptimisticChatThreadEvents$ = command(
  ({ set }, persisted: ChatThreadEventData) => {
    set(optimisticChatThreadEventsState$, (events) => {
      return filterUnsettledOptimisticChatThreadEvents(events, persisted);
    });
  },
);
