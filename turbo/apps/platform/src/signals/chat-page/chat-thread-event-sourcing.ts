import { syncVisibleGitFolders$ } from "../projects/project-git.ts";
import { sameMetadataEvents } from "../chat-database/same-metadata-events.ts";
import { metadataEventCursor } from "../external/idb-metadata-event-store.ts";
import { createOptimisticEdits } from "../chat-database/optimistic-edits.ts";
import { activeRoute$ } from "../active-route.ts";
import { apiClient$ } from "../api-client.ts";
import {
  syncMissingPrimaryThread$,
  syncPrimaryThread$,
} from "./sync-primary-thread.ts";
import { pathParams$ } from "../route.ts";
import { queryChatThreadEventDatabase$ } from "../chat-database/signals.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { dequal } from "dequal";
import { chatThreadMetadataContract } from "@okouai/api-contracts/client/chat-threads";
import type {
  ChatThreadMetadata,
  ChatThreadWorkspace,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { ModelSettings } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import type { EventDrivenChatThread } from "@okouai/core/chat-thread-event-replay";
import { visibleChatThreads } from "../chat-database/visible-chat-threads.ts";
import { accept } from "../../lib/accept.ts";
import { equalArrays } from "../../lib/equality.ts";
import { nowDate } from "../../lib/time.ts";
import { captureChatThreadMetadataShortcut$ } from "../../lib/posthog.ts";
import { resetSignal, createDeferredPromise } from "../utils.ts";
import type { SyncFrontierStream } from "@okouai/api-contracts/contracts/sync-frontier";
import type { ChatThreadEventQueryResult } from "../chat-database/types.ts";
import type {
  OptimisticChatThreadEvent,
  OptimisticChatThreadEventInput,
} from "./chat-thread-event-types.ts";

export interface ThreadMeta {
  readonly id: string;
  readonly title: string | null;
  readonly pinnedAt: string | null;
  readonly archived: boolean;
  readonly muted: boolean;
  readonly hasDraft?: boolean;
  readonly selectedModel: string | null;
  readonly modelSettings: ModelSettings;
  readonly serviceTier: "priority" | "ultrafast" | null;
  readonly workspace: ChatThreadWorkspace | null;
}

export interface ChatThreadListStructureEntry {
  readonly id: string;
  readonly projectId: string | null;
  readonly pinnedAt: string | null;
  readonly pinOrder: string | null;
  readonly archived: boolean;
  readonly muted: boolean;
}

interface ChatThreadEntityData {
  readonly thread: EventDrivenChatThread | null;
  readonly meta: ThreadMeta;
}

interface BootstrapThreadMetaEntry {
  readonly meta: ThreadMeta;
  readonly owner: object;
}

type CacheMissThreadMetaResolution =
  | { readonly source: "event-stream"; readonly meta: ThreadMeta | null }
  | {
      readonly source: "metadata";
      readonly meta: ThreadMeta;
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

function threadMetaFromThread(thread: EventDrivenChatThread): ThreadMeta {
  return {
    id: thread.id,
    title: thread.title,
    pinnedAt: thread.pinnedAt,
    archived: thread.archived,
    muted: thread.muted,
    hasDraft: thread.hasDraft ?? false,
    selectedModel: thread.selectedModel,
    modelSettings: thread.modelSettings,
    serviceTier: thread.serviceTier,
    workspace: thread.workspace,
  };
}

function sameThreadMeta(previous: ThreadMeta, next: ThreadMeta): boolean {
  return (
    previous.id === next.id &&
    previous.title === next.title &&
    previous.pinnedAt === next.pinnedAt &&
    previous.archived === next.archived &&
    previous.muted === next.muted &&
    (previous.hasDraft ?? false) === (next.hasDraft ?? false) &&
    previous.selectedModel === next.selectedModel &&
    previous.modelSettings === next.modelSettings &&
    previous.serviceTier === next.serviceTier &&
    previous.workspace === next.workspace
  );
}

function sameEventDrivenThread(
  previous: EventDrivenChatThread,
  next: EventDrivenChatThread,
): boolean {
  return (
    sameThreadMeta(previous, next) &&
    previous.projectId === next.projectId &&
    previous.sortAt === next.sortAt &&
    previous.createdAt === next.createdAt &&
    previous.updatedAt === next.updatedAt &&
    (previous.pinOrder ?? null) === (next.pinOrder ?? null) &&
    previous.hidden === next.hidden &&
    previous.renamedAt === next.renamedAt
  );
}

function reconcileThreadEntityData(
  previous: ChatThreadEntityData,
  next: ChatThreadEntityData,
): ChatThreadEntityData {
  const modelSettings = dequal(
    previous.meta.modelSettings,
    next.meta.modelSettings,
  )
    ? previous.meta.modelSettings
    : next.meta.modelSettings;
  const workspace = dequal(previous.meta.workspace, next.meta.workspace)
    ? previous.meta.workspace
    : next.meta.workspace;

  const candidateMeta: ThreadMeta =
    modelSettings === next.meta.modelSettings &&
    workspace === next.meta.workspace
      ? next.meta
      : { ...next.meta, modelSettings, workspace };
  const meta = sameThreadMeta(previous.meta, candidateMeta)
    ? previous.meta
    : candidateMeta;

  let thread: EventDrivenChatThread | null;
  if (next.thread === null) {
    thread = null;
  } else {
    const candidateThread: EventDrivenChatThread =
      modelSettings === next.thread.modelSettings &&
      workspace === next.thread.workspace
        ? next.thread
        : { ...next.thread, modelSettings, workspace };
    thread =
      previous.thread !== null &&
      sameEventDrivenThread(previous.thread, candidateThread)
        ? previous.thread
        : candidateThread;
  }

  return thread === previous.thread && meta === previous.meta
    ? previous
    : { thread, meta };
}

function sameStructureEntry(
  previous: ChatThreadListStructureEntry,
  next: ChatThreadListStructureEntry,
): boolean {
  return (
    previous.id === next.id &&
    previous.projectId === next.projectId &&
    previous.pinnedAt === next.pinnedAt &&
    previous.pinOrder === next.pinOrder &&
    previous.archived === next.archived &&
    previous.muted === next.muted
  );
}

function sameThreadEntityMap(
  a: ReadonlyMap<string, InternalChatThread>,
  b: ReadonlyMap<string, InternalChatThread>,
): boolean {
  if (a.size !== b.size) {
    return false;
  }
  for (const [key, value] of a) {
    if (b.get(key) !== value) {
      return false;
    }
  }
  return true;
}

function createChatThreadSignals(initial: ChatThreadEntityData) {
  const data$ = state(initial);
  const snapshot$ = computed((get): EventDrivenChatThread | null => {
    return get(data$).thread;
  });
  const meta$ = computed((get): ThreadMeta => {
    return get(data$).meta;
  });
  const title$ = computed((get): string | null => {
    return get(data$).meta.title;
  });
  const pinned$ = computed((get): boolean => {
    return get(data$).meta.pinnedAt !== null;
  });
  const muted$ = computed((get): boolean => {
    return get(data$).meta.muted;
  });
  const projectId$ = computed((get): string | null => {
    return get(data$).thread?.projectId ?? null;
  });
  const update$ = command(({ set }, next: ChatThreadEntityData) => {
    set(data$, (previous) => {
      return reconcileThreadEntityData(previous, next);
    });
  });
  return {
    id: initial.meta.id,
    snapshot$,
    meta$,
    title$,
    pinned$,
    muted$,
    projectId$,
    update$,
  };
}
type InternalChatThread = ReturnType<typeof createChatThreadSignals>;
export type ChatThreadSignals = Omit<InternalChatThread, "update$">;

const chatThreadEventState$ = state<ChatThreadEventQueryResult>({
  snapshot: null,
  events: [],
});
const internalCanonicalThreads$ = state<readonly EventDrivenChatThread[]>([]);
const internalEffectiveThreads$ = state<readonly EventDrivenChatThread[]>([]);
const internalThreadsById$ = state<ReadonlyMap<string, InternalChatThread>>(
  new Map(),
);
const internalThreadListStructure$ = state<
  readonly ChatThreadListStructureEntry[]
>([]);

/** Membership without optimistic moves, for server-backed Project directories. */
export const canonicalProjectChatThreads$ = computed((get) => {
  return get(internalCanonicalThreads$);
});
export const hasCanonicalChatThreads$ = computed((get): boolean => {
  return get(internalCanonicalThreads$).length > 0;
});
export const eventDrivenChatThreads$ = computed((get) => {
  return get(internalEffectiveThreads$);
});
export const chatThreadsById$ = computed(
  (get): ReadonlyMap<string, ChatThreadSignals> => {
    return get(internalThreadsById$);
  },
);
/** Fallback field signal for views reading an optional thread entity. */
export const missingThreadField$ = computed((): null => {
  return null;
});

/** Ordered list membership and sort/filter keys; omits content fields like title and hasDraft. */
export const threadListStructure$ = computed((get) => {
  return get(internalThreadListStructure$);
});

const threadEdits = createOptimisticEdits<OptimisticChatThreadEvent>(
  computed((get) => {
    return new Set(
      get(chatThreadEventState$).events.map((event) => {
        return event.id;
      }),
    );
  }),
  optimisticThreadField,
);
const bootstrapThreadMetaState$ = state<
  ReadonlyMap<string, BootstrapThreadMetaEntry>
>(new Map());
const chatThreadEventSyncVersion$ = state(0);

const syncChatThreads$ = command(({ get, set }): void => {
  const eventState = get(chatThreadEventState$);
  const canonical = visibleChatThreads(eventState);
  const pendingEdits = get(threadEdits.pending$);
  const effective = pendingEdits.length
    ? visibleChatThreads(eventState, pendingEdits)
    : canonical;
  const bootstrap = get(bootstrapThreadMetaState$);

  const currentById = get(internalThreadsById$);
  const previousEffective = get(internalEffectiveThreads$);
  const nextById = new Map<string, InternalChatThread>();
  const nextEffective: EventDrivenChatThread[] = [];
  const nextStructure: ChatThreadListStructureEntry[] = [];
  let effectiveChanged = previousEffective.length !== effective.length;

  for (let i = 0; i < effective.length; i += 1) {
    const thread = effective[i]!;
    const data: ChatThreadEntityData = {
      thread,
      meta: threadMetaFromThread(thread),
    };
    const existing = currentById.get(thread.id);
    let entity: InternalChatThread;
    if (existing) {
      set(existing.update$, data);
      entity = existing;
    } else {
      entity = createChatThreadSignals(data);
    }
    nextById.set(thread.id, entity);
    const stableThread = get(entity.snapshot$)!;
    nextEffective.push(stableThread);
    if (!effectiveChanged && previousEffective[i] !== stableThread) {
      effectiveChanged = true;
    }
    nextStructure.push({
      id: stableThread.id,
      projectId: stableThread.projectId,
      pinnedAt: stableThread.pinnedAt,
      pinOrder: stableThread.pinOrder ?? null,
      archived: stableThread.archived,
      muted: stableThread.muted,
    });
  }

  for (const { meta } of bootstrap.values()) {
    if (nextById.has(meta.id)) {
      continue;
    }
    const data: ChatThreadEntityData = { thread: null, meta };
    const existing = currentById.get(meta.id);
    if (existing) {
      set(existing.update$, data);
      nextById.set(meta.id, existing);
    } else {
      nextById.set(meta.id, createChatThreadSignals(data));
    }
  }

  if (!sameThreadEntityMap(currentById, nextById)) {
    set(internalThreadsById$, nextById);
  }
  const previousStructure = get(internalThreadListStructure$);
  if (!equalArrays(previousStructure, nextStructure, sameStructureEntry)) {
    set(internalThreadListStructure$, nextStructure);
  }
  if (effectiveChanged) {
    set(internalEffectiveThreads$, nextEffective);
  }
  const previousCanonical = get(internalCanonicalThreads$);
  const nextCanonical = pendingEdits.length
    ? canonical
    : effectiveChanged
      ? nextEffective
      : previousEffective;
  if (
    previousCanonical !== nextCanonical &&
    !equalArrays(previousCanonical, nextCanonical, sameEventDrivenThread)
  ) {
    set(internalCanonicalThreads$, nextCanonical);
  }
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
        set(syncChatThreads$);
      },
      { once: true },
    );
    const next = new Map(get(bootstrapThreadMetaState$));
    next.set(meta.id, { meta, owner });
    set(bootstrapThreadMetaState$, next);
    set(syncChatThreads$);
    return true;
  },
);

// One pair of readiness gates per application, installed before routes and
// realtime can read the list. A metadata lookup may finish first or leave its
// page, but its canonical refresh still belongs to the shared event source.
function createThreadEventSession(signal: AbortSignal) {
  return {
    hydrated: createDeferredPromise<void>(signal),
    canonical: createDeferredPromise<void>(signal),
    refresh$: command(({ set }) => {
      return set(catchUpChatThreadEventSource$, signal);
    }),
  };
}

const session$ = state<ReturnType<typeof createThreadEventSession> | null>(
  null,
);

export const prepareChatThreadEventSource$ = command(
  ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(session$, createThreadEventSession(signal));
  },
);

const threadEventSession$ = computed((get) => {
  const session = get(session$);
  if (!session) {
    throw new Error("Chat thread events require application setup");
  }
  return session;
});

export const optimisticChatThreadCreateIds$ = computed(
  (get): ReadonlySet<string> => {
    return new Set(
      get(threadEdits.edits$).flatMap((event) => {
        return event.kind === "created" ? [event.chatThreadId] : [];
      }),
    );
  },
);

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

const applyPersistedChatThreadEventResult$ = command(
  (
    { get, set },
    result: ChatThreadEventQueryResult,
    signal: AbortSignal,
    clearBootstrap = false,
  ): void => {
    const eventsChanged = !sameMetadataEvents(
      get(chatThreadEventState$),
      result,
    );
    const clearedBootstrap =
      clearBootstrap && get(bootstrapThreadMetaState$).size > 0;
    if (clearedBootstrap) {
      set(bootstrapThreadMetaState$, new Map());
    }
    if (eventsChanged) {
      set(chatThreadEventState$, result);
    } else if (
      !get(threadEdits.edits$).length &&
      !clearedBootstrap &&
      !get(bootstrapThreadMetaState$).size
    ) {
      return;
    }
    set(threadEdits.reconcile$);
    set(syncChatThreads$);
    set(syncVisibleGitFolders$);
    set(syncCurrentChatThreadDocumentTitle$, signal);
  },
);

export const hydrateChatThreadEventCache$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<number | undefined> => {
    signal.throwIfAborted();
    const session = get(threadEventSession$);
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
    if (session !== get(threadEventSession$)) {
      return undefined;
    }
    // A realtime catch-up can finish before the older IndexedDB read.
    if (!session.canonical.settled() && !session.hydrated.settled()) {
      set(applyPersistedChatThreadEventResult$, cached, signal);
    }
    if (!session.hydrated.settled()) {
      session.hydrated.resolve();
    }
    return cached.snapshot === null
      ? undefined
      : (metadataEventCursor(cached) ?? 0);
  },
);

// Each caller runs its own catch-up: a mutation can commit after an older sync
// has already read its result, so sharing one in-flight refresh would serve a
// stale answer. Failure remains a rejection, never authoritative not-found.
const catchUpChatThreadsInternal$ = command(
  async (
    { get, set },
    frontier: SyncFrontierStream | undefined,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const session = get(threadEventSession$);
    const currentSeqId = metadataEventCursor(get(chatThreadEventState$));
    const result = await set(
      queryChatThreadEventDatabase$,
      {
        dataKey: { kind: "chat-thread-event" },
        afterSeqId: currentSeqId,
        consistency: "catch-up",
        frontier,
      },
      signal,
    );
    signal.throwIfAborted();
    if (session !== get(threadEventSession$)) {
      return;
    }
    // An older request may finish after realtime has advanced the list.
    // The first canonical result still takes precedence over the local cache.
    if (
      session.canonical.settled() &&
      (metadataEventCursor(result) ?? 0) <
        (metadataEventCursor(get(chatThreadEventState$)) ?? 0)
    ) {
      return;
    }
    set(applyPersistedChatThreadEventResult$, result, signal, true);
    set(chatThreadEventSyncVersion$, get(chatThreadEventSyncVersion$) + 1);

    if (!session.canonical.settled()) {
      session.canonical.resolve();
    }
  },
);

export const catchUpChatThreadEventSource$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    await set(catchUpChatThreadsInternal$, undefined, signal);
  },
);

export const catchUpChatThreadEventSourceWithFrontier$ = command(
  async (
    { set },
    frontier: SyncFrontierStream,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(catchUpChatThreadsInternal$, frontier, signal);
  },
);

export const initializeChatThreadEventSourceWithFrontier$ = command(
  async (
    { get, set },
    frontier: SyncFrontierStream,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!get(threadEventSession$).hydrated.settled()) {
      await set(hydrateChatThreadEventCache$, signal);
    }
    await set(catchUpChatThreadsInternal$, frontier, signal);
  },
);

export function optimisticChatThreadCreateUnsettled(threadId: string) {
  return computed((get): boolean => {
    return get(optimisticChatThreadCreateIds$).has(threadId);
  });
}

export function threadMeta(threadId: string): Computed<ThreadMeta | null> {
  return computed((get): ThreadMeta | null => {
    const thread = get(chatThreadsById$).get(threadId);
    return thread ? get(thread.meta$) : null;
  });
}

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
    workspace: metadata.workspace,
  };
}

const attemptThreadMetadataShortcut$ = command(
  async (
    { get, set },
    threadId: string,
    signal: AbortSignal,
  ): Promise<ThreadMetadataShortcutAttempt> => {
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
    signal.throwIfAborted();
    if (result.status === 404 || result.body.hidden) {
      set(captureChatThreadMetadataShortcut$, "not-found");
      return { source: "metadata-unavailable" };
    }
    set(captureChatThreadMetadataShortcut$, "hit");
    return { source: "metadata", meta: threadMetaFromMetadata(result.body) };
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
    const thread = get(chatThreadsById$).get(threadId);
    return {
      source: "event-stream",
      meta: thread ? get(thread.meta$) : null,
    };
  },
);

async function resolveCacheMissThreadMetaAttempts(
  metadata: Promise<ThreadMetadataShortcutAttempt>,
  eventStream: Promise<CacheMissThreadMetaResolution>,
): Promise<CacheMissThreadMetaResolution> {
  const first = await Promise.race([metadata, eventStream]);
  // A completed list is authoritative even when the requested ID is absent.
  return first.source === "metadata-unavailable" ? await eventStream : first;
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
      const resolution = await resolveCacheMissThreadMetaAttempts(
        metadataShortcut,
        eventStream,
      );
      signal.throwIfAborted();
      raceSignal.throwIfAborted();
      set(resetRace$);
      return resolution;
    },
  );

  return command(
    async (
      { get, set },
      threadId: string,
      signal: AbortSignal,
    ): Promise<ThreadMetaLookupResult> => {
      signal.throwIfAborted();
      let entity = get(chatThreadsById$).get(threadId);
      let meta = entity ? get(entity.meta$) : null;
      if (meta) {
        return { meta, resolutionPath: "current-projection" };
      }

      const cacheHydrationStartedAt = performance.now();
      const session = get(threadEventSession$);
      await session.hydrated.promise;
      signal.throwIfAborted();
      const cacheHydrationWaitMs = Math.round(
        performance.now() - cacheHydrationStartedAt,
      );
      entity = get(chatThreadsById$).get(threadId);
      meta = entity ? get(entity.meta$) : null;
      if (meta) {
        return {
          cacheHydrationWaitMs,
          meta,
          resolutionPath: "after-cache-hydration",
        };
      }

      const cacheMissResolutionStartedAt = performance.now();
      // Each miss after startup gets an independent canonical refresh.
      const canonicalEventStreamReady = session.canonical.settled()
        ? set(session.refresh$)
        : session.canonical.promise;
      const syncVersion = get(chatThreadEventSyncVersion$);
      const resolution = await set(
        resolveCacheMissThreadMeta$,
        threadId,
        canonicalEventStreamReady,
        signal,
      );
      signal.throwIfAborted();
      if (resolution.source === "metadata") {
        const registered = set(
          registerBootstrapThreadMeta$,
          resolution.meta,
          syncVersion,
          signal,
        );
        if (!registered) {
          const canonicalEntity = get(chatThreadsById$).get(threadId);
          meta =
            canonicalEntity && get(canonicalEntity.snapshot$) !== null
              ? get(canonicalEntity.meta$)
              : null;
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
    const entity = get(chatThreadsById$).get(threadId);
    const meta =
      entity && get(entity.snapshot$) !== null ? get(entity.meta$) : null;
    signal.throwIfAborted();
    if (meta) {
      set(syncPrimaryThread$, meta, signal);
    } else {
      set(syncMissingPrimaryThread$);
    }
  },
);

export const discardOptimisticChatThreadEvent$ = command(
  ({ set }, id: string) => {
    set(threadEdits.discard$, id);
    set(syncChatThreads$);
  },
);

export const registerOptimisticChatThreadEvent$ = command(
  ({ get, set }, input: OptimisticChatThreadEventInput) => {
    const event: OptimisticChatThreadEvent = {
      title: null,
      selectedModel: null,
      serviceTier: null,
      computerUseHostId: null,
      cloudBrowserEnabled: true,
      createdAt: nowDate().toISOString(),
      ...input,
    };
    if (
      !get(threadEdits.edits$).some((existing) => {
        return existing.id === event.id;
      })
    ) {
      set(threadEdits.append$, event);
      set(syncChatThreads$);
    }
    set(syncVisibleGitFolders$);
  },
);
