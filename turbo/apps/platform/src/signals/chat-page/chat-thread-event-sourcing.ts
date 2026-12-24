import { syncVisibleGitFolders$ } from "../projects/project-git.ts";
import { confirmThreadCreation$ } from "./chat-thread-creation.ts";
import { sameMetadataEvents } from "../chat-database/same-metadata-events.ts";
import { metadataEventCursor } from "../external/idb-metadata-event-store.ts";
import { createOptimisticEdits } from "../chat-database/optimistic-edits.ts";
import { activeRoute$ } from "../active-route.ts";
import { apiClient$ } from "../api-client.ts";
import {
  syncMissingPrimaryThread$,
  syncPrimaryThread$,
} from "./sync-primary-thread.ts";
import { rootSignal$ } from "../root-signal.ts";
import { pageSignal$ } from "../page-signal.ts";
import { pathParams$ } from "../route.ts";
import { queryChatThreadEventDatabase$ } from "../chat-database/signals.ts";
import { command, computed, state, type Command } from "ccstate";
import { chatThreadMetadataContract } from "@okouai/api-contracts/client/chat-threads";
import type {
  ChatThreadMetadata,
  ChatThreadWorkspace,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { ModelSettings } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { visibleChatThreads } from "../chat-database/visible-chat-threads.ts";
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

interface ThreadMetadataShortcutResponse {
  readonly metadata: ChatThreadMetadata | null;
  readonly outcome: Exclude<
    ChatThreadMetadataShortcutOutcome,
    "transport-failure"
  >;
}

const chatThreadEventState$ = state<ChatThreadEventQueryResult>({
  snapshot: null,
  events: [],
});
/** Membership without optimistic moves, for server-backed Project directories. */
export const canonicalProjectChatThreads$ = computed((get) => {
  return visibleChatThreads(get(chatThreadEventState$));
});
// A create request can be confirmed by the list before its HTTP response.
// Match it like a creation, but never replay the request as a sidebar row.
interface CreationRequest {
  readonly kind: "creating";
  readonly id: string;
  readonly chatThreadId: string;
}

type ThreadEdit = OptimisticChatThreadEvent | CreationRequest;
const threadEdits = createOptimisticEdits<ThreadEdit>(
  computed((get) => {
    const { events, compactedEventIds } = get(chatThreadEventState$);
    const ids = new Set(compactedEventIds);
    for (const event of events) {
      ids.add(event.id);
    }
    return ids;
  }),
  optimisticThreadField,
);
const bootstrapThreadMetaState$ = state<
  ReadonlyMap<string, BootstrapThreadMetaEntry>
>(new Map());
const chatThreadEventSyncVersion$ = state(0);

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
function optimisticThreadField(event: ThreadEdit): string | null {
  const field = threadFieldKind(event);
  return field === null ? null : `${event.chatThreadId}:${field}`;
}

function threadFieldKind(event: ThreadEdit): string | null {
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
    case "creating":
    case "created":
    case "deleted": {
      return null;
    }
  }
}

const reconcileThreadEdits$ = command(({ get, set }) => {
  const { snapshot } = get(chatThreadEventState$);
  // A snapshot retains the client thread ID but not the individual event
  // IDs. Only creation is proven by the presence of the thread itself.
  set(threadEdits.reconcile$, (edit) => {
    return (
      (edit.kind === "created" || edit.kind === "creating") &&
      snapshot !== null &&
      snapshot.chatThreads.some((thread) => {
        return thread.id === edit.chatThreadId;
      })
    );
  });
});

const applyPersistedChatThreadEventResult$ = command(
  (
    { get, set },
    result: ChatThreadEventQueryResult,
    signal: AbortSignal,
  ): void => {
    const current = get(chatThreadEventState$);
    // A slow refresh with no new events can return its original cache after
    // another refresh has already applied a deletion.
    if (
      (metadataEventCursor(result) ?? 0) < (metadataEventCursor(current) ?? 0)
    ) {
      return;
    }
    if (
      result.compactedEventIds?.length ||
      !sameMetadataEvents(current, result)
    ) {
      set(chatThreadEventState$, result);
    } else if (
      !get(threadEdits.edits$).length &&
      !get(bootstrapThreadMetaState$).size
    ) {
      return;
    }
    const creating = get(optimisticChatThreadCreateIds$);
    set(reconcileThreadEdits$);
    // A receipt can precede a failed POST or arrive after the retry appears.
    // A compacted creation and deletion settle the request without opening a draft.
    for (const id of creating) {
      if (!get(optimisticChatThreadCreateIds$).has(id)) {
        set(confirmThreadCreation$, id, set(hasNewThreadTarget$, id));
      }
    }
    set(syncVisibleGitFolders$);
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
    const currentSeqId = metadataEventCursor(get(chatThreadEventState$));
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
    if (get(bootstrapThreadMetaState$).size > 0) {
      set(bootstrapThreadMetaState$, new Map());
    }
    set(chatThreadEventSyncVersion$, get(chatThreadEventSyncVersion$) + 1);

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

export const eventDrivenChatThreads$ = computed((get) => {
  const edits = get(threadEdits.pending$).filter((edit) => {
    return edit.kind !== "creating";
  });
  return edits.length
    ? visibleChatThreads(get(chatThreadEventState$), edits)
    : get(canonicalProjectChatThreads$);
});

export function optimisticChatThreadCreateUnsettled(threadId: string) {
  return computed((get): boolean => {
    return get(optimisticChatThreadCreateIds$).has(threadId);
  });
}

const canonicalThreadMetaMap$ = computed((get) => {
  const metaById = new Map<string, ThreadMeta>();
  for (const thread of get(eventDrivenChatThreads$)) {
    metaById.set(thread.id, {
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
    });
  }
  return metaById;
});

// A first input always has a registered creation before it can be sent.
// A missing row here means that even its local creation has been reconciled
// and the list has since removed it. An older empty snapshot cannot do this.
export const hasNewThreadTarget$ = command(({ get }, threadId: string) => {
  return get(canonicalThreadMetaMap$).has(threadId);
});

export const chatThreadMetaMap$ = computed((get) => {
  const canonical = get(canonicalThreadMetaMap$);
  const bootstrap = get(bootstrapThreadMetaState$);
  if (!bootstrap.size) {
    return canonical;
  }
  const metaById = new Map(canonical);
  for (const { meta } of bootstrap.values()) {
    if (!canonical.has(meta.id)) {
      metaById.set(meta.id, meta);
    }
  }
  return metaById;
});

export function threadMeta(threadId: string) {
  return computed((get): ThreadMeta | null => {
    return get(chatThreadMetaMap$).get(threadId) ?? null;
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
    if (result.status === 404 || result.body.hidden) {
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
    const meta = get(canonicalThreadMetaMap$).get(threadId);
    signal.throwIfAborted();
    if (meta) {
      set(syncPrimaryThread$, meta, signal);
    } else {
      set(syncMissingPrimaryThread$);
    }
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
        return existing.kind !== "creating" && existing.id === event.id;
      })
    ) {
      set(threadEdits.append$, event);
    }
    set(reconcileThreadEdits$);
    set(syncVisibleGitFolders$);
  },
);

const releaseCreationRequest$ = command(
  ({ get, set }, request: CreationRequest) => {
    if (!get(threadEdits.edits$).includes(request)) {
      return false;
    }
    set(threadEdits.reconcile$, (edit) => {
      return edit === request;
    });
    return true;
  },
);

export function createThreadRegistration() {
  const createdThreadId$ = state<string | null>(null);
  const resetRetry$ = resetSignal();
  return command(
    async (
      { get, set },
      event: OptimisticChatThreadEventInput & { readonly kind: "created" },
      create: () => Promise<void>,
      signal: AbortSignal,
    ) => {
      // Finish matching the previous attempt before deciding what to retry.
      const retry = set(resetRetry$, get(pageSignal$));
      if (get(createdThreadId$) === event.chatThreadId) {
        return;
      }
      const request: CreationRequest = {
        kind: "creating",
        id: event.id,
        chatThreadId: event.chatThreadId,
      };
      set(threadEdits.append$, request);
      set(reconcileThreadEdits$);
      const creation = get(threadEdits.edits$).includes(request)
        ? create()
        : undefined;
      const [result] = await Promise.allSettled([creation]);
      if (signal.aborted) {
        set(releaseCreationRequest$, request);
        signal.throwIfAborted();
      }
      if (result.status === "rejected") {
        // A failed POST can still appear in a later list sync. Leave its
        // invisible registration in the same receipt buffer until the next
        // attempt or page exit, even if the list compacts in between.
        const finish = () => {
          if (!set(releaseCreationRequest$, request)) {
            set(createdThreadId$, request.chatThreadId);
          }
        };
        if (retry.aborted) {
          finish();
        } else {
          retry.addEventListener("abort", finish, { once: true });
        }
        throw result.reason;
      }
      set(createdThreadId$, event.chatThreadId);
      if (set(releaseCreationRequest$, request)) {
        set(registerOptimisticChatThreadEvent$, event);
      }
    },
  );
}
