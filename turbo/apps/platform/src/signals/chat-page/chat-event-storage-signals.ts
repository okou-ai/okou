import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { chatEventFromRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import type { ClientChatEvent as ApiChatEvent } from "@okouai/api-contracts/contracts/chat-threads";
import { captureTaskCompletedSuccessfully } from "../../lib/posthog.ts";
import type { ChatEventDataKey } from "../chat-database/types.ts";
import { queryChatEventDatabase$ } from "../chat-database/signals.ts";
import { reloadBillingStatus$ } from "../okou-page/billing.ts";
import { notifyChatEventsChanged$ } from "./chat-event-change-registry.ts";
import type { SyncChatEventsOptions } from "./chat-event-signal-registry.ts";
import type { ChatEvent } from "./chat-event-types.ts";
import {
  deriveServerRunStateFromChatEvents,
  type RunIndicatorState,
} from "@okouai/api-contracts/contracts/chat-run-state";
import {
  appendOptimisticChatEvent$,
  createOptimisticChatEventEntry,
  createOptimisticChatEventsForThread,
  reconcileOptimisticChatEvents$,
  type OptimisticChatEventEntry,
  type OptimisticChatEventInput,
} from "./optimistic-chat-events.ts";
export type AppendOptimisticEventCommand = Command<
  Promise<void>,
  [OptimisticChatEventInput, AbortSignal]
>;

type PersistedChatEvent = ApiChatEvent & Pick<ChatEvent, "contextType">;

type PersistentChatEvents$ = State<PersistedChatEvent[]>;

/**
 * Email provenance is already on raw rows, including pre-label messages.
 * Keep it as Web display metadata without changing the canonical message.
 */
function storedChatEvent(row: ChatEventRow): PersistedChatEvent {
  return {
    ...chatEventFromRow(row),
    contextType: row.contextType,
  };
}

function completedRunIdsFromEvents(
  events: readonly PersistedChatEvent[],
): string[] {
  const ids = new Set<string>();
  for (const event of events) {
    if (event.eventType === "run.completed" && event.runId !== undefined) {
      ids.add(event.runId);
    }
  }
  return Array.from(ids);
}

function reportNewCompletedRuns({
  persistentEvents,
  events,
}: {
  persistentEvents: readonly PersistedChatEvent[];
  events: readonly PersistedChatEvent[];
}): boolean {
  const reportedCompletedRunIds = new Set(
    completedRunIdsFromEvents(persistentEvents),
  );
  const newlyCompletedRunIds = completedRunIdsFromEvents(events).filter(
    (runId) => {
      return !reportedCompletedRunIds.has(runId);
    },
  );
  for (const _ of newlyCompletedRunIds) {
    captureTaskCompletedSuccessfully();
  }
  return newlyCompletedRunIds.length > 0;
}

/**
 * An insufficient-credits rejection is rendered with the org's billing state,
 * so a newly persisted one refreshes that state instead of trusting a copy
 * loaded before the credits ran out. A rejection is new when it follows the
 * last known persisted event, or when it resolves a user message this page is
 * still showing optimistically (a new thread's first send has no persisted
 * baseline). Other rejections in the first merge of a thread's history are
 * old, and the billing state loaded with the page covers them.
 */
function hasNewInsufficientCreditsRejection({
  persistentEvents,
  events,
  pendingUserMessageIds,
}: {
  persistentEvents: readonly PersistedChatEvent[];
  events: readonly PersistedChatEvent[];
  pendingUserMessageIds: ReadonlySet<string>;
}): boolean {
  const lastKnownSeqId = persistentEvents.at(-1)?.seqId;
  return events.some((event) => {
    if (
      event.eventType !== "input.rejected" ||
      event.error !== "insufficient_credits"
    ) {
      return false;
    }
    return (
      (lastKnownSeqId !== undefined && event.seqId > lastKnownSeqId) ||
      pendingUserMessageIds.has(event.id) ||
      (event.revokesEventId !== undefined &&
        pendingUserMessageIds.has(event.revokesEventId))
    );
  });
}

function mergePersistentEvents(
  eventSets: readonly (readonly PersistedChatEvent[])[],
): PersistedChatEvent[] {
  const byId = new Map<string, PersistedChatEvent>();
  for (const events of eventSets) {
    for (const event of events) {
      byId.set(event.id, event);
    }
  }
  return Array.from(byId.values()).sort((left, right) => {
    return left.seqId - right.seqId;
  });
}

function locallyStartedRunIds(
  events: readonly PersistedChatEvent[],
  localInputIds: ReadonlySet<string>,
): ReadonlySet<string> {
  const responseRunIds = new Set<string>();
  const localRunIds = new Set<string>();
  for (const event of events) {
    if (event.runId === undefined) {
      continue;
    }
    if (event.eventType === "output.message" && event.content) {
      responseRunIds.add(event.runId);
    }
    if (
      event.eventType === "input.prompt" &&
      !responseRunIds.has(event.runId) &&
      (localInputIds.has(event.id) ||
        (event.revokesEventId !== undefined &&
          localInputIds.has(event.revokesEventId)))
    ) {
      localRunIds.add(event.runId);
    }
  }
  return localRunIds;
}

function createResponseFeedbackHistory(
  persistentEvents$: PersistentChatEvents$,
) {
  // The first server catch-up includes uncached history, not just live output.
  const initialResponseRunIds$ = state<ReadonlySet<string> | null>(null);
  const initialLocalInputIds$ = state<ReadonlySet<string>>(new Set());
  const newResponseRunIds$ = computed((get): ReadonlySet<string> => {
    const events = get(persistentEvents$);
    const initialRunIds = get(initialResponseRunIds$);
    if (initialRunIds === null) {
      return locallyStartedRunIds(events, get(initialLocalInputIds$));
    }
    return new Set(
      events.flatMap((event) => {
        return event.eventType === "output.message" &&
          event.content &&
          event.runId !== undefined &&
          !initialRunIds.has(event.runId)
          ? [event.runId]
          : [];
      }),
    );
  });
  const captureLocalInputs$ = command(
    ({ get, set }, inputIds: readonly string[]) => {
      if (get(initialResponseRunIds$) === null) {
        set(
          initialLocalInputIds$,
          new Set([...get(initialLocalInputIds$), ...inputIds]),
        );
      }
    },
  );
  const captureInitialHistory$ = command(
    ({ get, set }, events: readonly PersistedChatEvent[]) => {
      if (get(initialResponseRunIds$) !== null) {
        return;
      }
      const localRunIds = locallyStartedRunIds(
        events,
        get(initialLocalInputIds$),
      );
      set(
        initialResponseRunIds$,
        new Set(
          events.flatMap((event) => {
            return event.eventType === "output.message" &&
              event.content &&
              event.runId !== undefined &&
              !localRunIds.has(event.runId)
              ? [event.runId]
              : [];
          }),
        ),
      );
      set(initialLocalInputIds$, new Set());
    },
  );
  return { newResponseRunIds$, captureLocalInputs$, captureInitialHistory$ };
}

function createStoredChatEventsComputed({
  persistentEvents$,
  optimisticEvents$,
}: {
  persistentEvents$: PersistentChatEvents$;
  optimisticEvents$: Computed<OptimisticChatEventEntry[]>;
}): Computed<ChatEvent[]> {
  return computed((get): ChatEvent[] => {
    const persistentEvents = get(persistentEvents$);
    const serverIds = new Set(
      persistentEvents.map((event) => {
        return event.id;
      }),
    );
    const optimisticEvents = get(optimisticEvents$).filter((entry) => {
      return !serverIds.has(entry.event.id);
    });
    return [
      ...persistentEvents,
      ...optimisticEvents.map((entry) => {
        const association = entry.optimisticUserMessageAssociation;
        return association === undefined
          ? entry.event
          : {
              ...entry.event,
              optimisticUserMessageAssociation: association,
            };
      }),
    ];
  });
}

function createChatDatabaseEventSignals({
  threadId,
  persistentChatEvents$,
  chatEvents$,
  mergePersistentEvents$,
}: {
  readonly threadId: string;
  readonly persistentChatEvents$: PersistentChatEvents$;
  readonly chatEvents$: Computed<ChatEvent[]>;
  readonly mergePersistentEvents$: Command<
    Promise<void>,
    [PersistedChatEvent[], AbortSignal]
  >;
}) {
  const dataKey: ChatEventDataKey = { kind: "chat-event", threadId };
  const load$ = command(async ({ set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const rows = await set(
      queryChatEventDatabase$,
      { dataKey, afterSeqId: null, consistency: "cache-only" },
      signal,
    );
    signal.throwIfAborted();
    if (rows.length === 0) {
      return;
    }
    const events = rows.map((row) => {
      return storedChatEvent(row);
    });
    set(persistentChatEvents$, (previous) => {
      return mergePersistentEvents([previous, events]);
    });
    set(reconcileOptimisticChatEvents$, { threadId, events });
    await set(notifyChatEventsChanged$, chatEvents$, signal);
  });
  const sync$ = command(
    async (
      { get, set },
      options: SyncChatEventsOptions | undefined,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      const afterSeqId = get(persistentChatEvents$).at(-1)?.seqId ?? null;
      // An earlier refresh can populate the local cache before this page
      // receives its result. Cached rows alone do not cover a newer realtime
      // notification, so every sync must catch up to the server's event tail
      // unless its sequence watermark is already cached locally.
      const rows = await set(
        queryChatEventDatabase$,
        {
          dataKey,
          afterSeqId,
          consistency: "catch-up",
          ...(options?.syncThroughSeqId !== undefined
            ? { syncThroughSeqId: options.syncThroughSeqId }
            : {}),
        },
        signal,
      );
      signal.throwIfAborted();
      await set(
        mergePersistentEvents$,
        rows.map((row) => {
          return storedChatEvent(row);
        }),
        signal,
      );
      signal.throwIfAborted();
    },
  );
  return { load$, sync$ };
}

export function createChatEventStorageSignals({
  threadId,
}: {
  threadId: string;
}) {
  const persistentChatEvents$ = state<PersistedChatEvent[]>([]);
  const feedbackHistory = createResponseFeedbackHistory(persistentChatEvents$);
  const terminatedRunIds$ = computed((get): ReadonlySet<string> => {
    const terminated = new Set<string>();
    for (const event of get(persistentChatEvents$)) {
      if (
        (event.eventType === "run.completed" ||
          event.eventType === "run.failed" ||
          event.eventType === "run.cancelled") &&
        event.runId !== undefined
      ) {
        terminated.add(event.runId);
      }
    }
    return terminated;
  });
  const optimisticEvents$ = createOptimisticChatEventsForThread(threadId);
  const hasOptimisticUserMessage$ = computed((get): boolean => {
    return get(optimisticEvents$).some((entry) => {
      return entry.optimisticUserMessageAssociation !== undefined;
    });
  });
  const serverRunState$ = computed((get): RunIndicatorState => {
    return deriveServerRunStateFromChatEvents(get(persistentChatEvents$));
  });
  const chatEvents$ = createStoredChatEventsComputed({
    persistentEvents$: persistentChatEvents$,
    optimisticEvents$,
  });
  const appendOptimisticEvent$: AppendOptimisticEventCommand = command(
    async (
      { set },
      input: OptimisticChatEventInput,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      if (input.optimisticUserMessageAssociation !== undefined) {
        set(feedbackHistory.captureLocalInputs$, [input.event.id]);
      }
      set(appendOptimisticChatEvent$, createOptimisticChatEventEntry(input));
      await set(notifyChatEventsChanged$, chatEvents$, signal);
    },
  );
  const mergePersistentEvents$ = command(
    async (
      { get, set },
      events: PersistedChatEvent[],
      signal: AbortSignal,
    ): Promise<void> => {
      const persistentEvents = get(persistentChatEvents$);
      if (events.length === 0) {
        set(feedbackHistory.captureInitialHistory$, persistentEvents);
        return;
      }
      const merged = mergePersistentEvents([persistentEvents, events]);
      set(feedbackHistory.captureInitialHistory$, merged);
      reportNewCompletedRuns({ persistentEvents, events });
      const pendingUserMessageIds = new Set(
        get(optimisticEvents$).flatMap((entry) => {
          return entry.optimisticUserMessageAssociation === undefined
            ? []
            : [entry.event.id];
        }),
      );
      if (
        hasNewInsufficientCreditsRejection({
          persistentEvents,
          events,
          pendingUserMessageIds,
        })
      ) {
        set(reloadBillingStatus$);
      }
      set(persistentChatEvents$, merged);
      set(reconcileOptimisticChatEvents$, { threadId, events });
      await set(notifyChatEventsChanged$, chatEvents$, signal);
      signal.throwIfAborted();
    },
  );
  const chatDatabase = createChatDatabaseEventSignals({
    threadId,
    persistentChatEvents$,
    chatEvents$,
    mergePersistentEvents$,
  });
  const syncRemoteEvents$ = chatDatabase.sync$;
  const initializeIndexedDbEvents$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      // Keep first-send lineage before cached input reconciles its optimistic row.
      set(
        feedbackHistory.captureLocalInputs$,
        get(optimisticEvents$).flatMap((entry) => {
          return entry.optimisticUserMessageAssociation === undefined
            ? []
            : [entry.event.id];
        }),
      );
      await set(chatDatabase.load$, signal);
    },
  );

  return {
    chatEvents$,
    newResponseRunIds$: feedbackHistory.newResponseRunIds$,
    terminatedRunIds$,
    hasOptimisticUserMessage$,
    serverRunState$,
    initializeIndexedDbEvents$,
    appendOptimisticEvent$,
    syncRemoteEvents$,
  };
}
