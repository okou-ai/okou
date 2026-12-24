import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { command, computed, state, type Command, type State } from "ccstate";
import { chatEventFromRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import type { ClientChatEvent as ApiChatEvent } from "@okouai/api-contracts/contracts/chat-threads";
import { captureTaskCompletedSuccessfully } from "../../lib/posthog.ts";
import type { ChatEventDataKey } from "../chat-database/types.ts";
import { queryChatEventDatabase$ } from "../chat-database/signals.ts";
import { reloadBillingStatus$ } from "../okou-page/billing.ts";
import { notifyChatEventsChanged$ } from "./chat-event-change-registry.ts";
import type { SyncChatEventsOptions } from "./chat-event-signal-registry.ts";
import type { ChatEvent } from "./chat-event-types.ts";
import { isChatRunTerminalEventType } from "@okouai/api-contracts/contracts/chat-events";
import {
  appendOptimisticChatEvent$,
  createOptimisticChatEventEntry,
  createOptimisticChatEventsForThread,
  createSessionOutputPreviewForThread,
  reconcileOptimisticChatEvents$,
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

function clearsSessionOutputPreview(event: PersistedChatEvent): boolean {
  return (
    event.eventType === "output.message" ||
    event.eventType === "output.error" ||
    isChatRunTerminalEventType(event.eventType)
  );
}

function mergeEvents(
  previous: readonly PersistedChatEvent[],
  incoming: readonly PersistedChatEvent[],
) {
  const byId = new Map<string, PersistedChatEvent>();
  const serverIds = new Set<string>();
  const completedRunIds = new Set<string>();
  let clearSessionOutputPreview = false;
  for (const event of previous) {
    byId.set(event.id, event);
  }
  for (const event of incoming) {
    const isNew = !byId.has(event.id);
    byId.set(event.id, event);
    serverIds.add(event.id);
    if (event.eventType === "run.completed") {
      completedRunIds.add(event.runId);
    }
    if (isNew && clearsSessionOutputPreview(event)) {
      clearSessionOutputPreview = true;
    }
  }
  const merged = Array.from(byId.values()).sort((left, right) => {
    return left.seqId - right.seqId;
  });
  return { merged, serverIds, completedRunIds, clearSessionOutputPreview };
}

function reportNewCompletedRuns(
  previous: readonly PersistedChatEvent[],
  completed: ReadonlySet<string>,
) {
  if (!completed.size) {
    return;
  }
  const unreported = new Set(completed);
  for (const event of previous) {
    if (event.eventType === "run.completed") {
      unreported.delete(event.runId);
    }
  }
  for (const _ of unreported) {
    captureTaskCompletedSuccessfully();
  }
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

function responseHistory(
  events: readonly PersistedChatEvent[],
  localInputIds: ReadonlySet<string>,
) {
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
  return { localRunIds, responseRunIds };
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
      return responseHistory(events, get(initialLocalInputIds$)).localRunIds;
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
      const { responseRunIds, localRunIds } = responseHistory(
        events,
        get(initialLocalInputIds$),
      );
      for (const local of localRunIds) {
        responseRunIds.delete(local);
      }
      set(initialResponseRunIds$, responseRunIds);
      set(initialLocalInputIds$, new Set());
    },
  );
  return { newResponseRunIds$, captureLocalInputs$, captureInitialHistory$ };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.persistentChatEvents$
function createChatEventBuffers(threadId: string) {
  const persistentChatEvents$ = state<PersistedChatEvent[]>([]);
  const feedbackHistory = createResponseFeedbackHistory(persistentChatEvents$);
  const terminatedRunIds$ = computed((get): ReadonlySet<string> => {
    const terminated = new Set<string>();
    for (const event of get(persistentChatEvents$)) {
      if (
        isChatRunTerminalEventType(event.eventType) &&
        event.runId !== undefined
      ) {
        terminated.add(event.runId);
      }
    }
    return terminated;
  });
  const optimisticEvents$ = createOptimisticChatEventsForThread(threadId);
  const sessionOutputPreview$ = createSessionOutputPreviewForThread(threadId);
  const localInputIds$ = computed((get) => {
    return get(optimisticEvents$).flatMap((entry) => {
      return entry.optimisticUserMessageAssociation === undefined
        ? []
        : [entry.event.id];
    });
  });
  const hasOptimisticUserMessage$ = computed((get) => {
    return get(optimisticEvents$).some((entry) => {
      return (
        entry.optimisticUserMessageAssociation !== undefined &&
        !entry.failedRequest
      );
    });
  });
  const persistedIds$ = computed((get) => {
    return new Set(
      get(persistentChatEvents$).map((event) => {
        return event.id;
      }),
    );
  });
  const chatEvents$ = computed((get): ChatEvent[] => {
    const persisted = get(persistentChatEvents$);
    const localEvents = get(optimisticEvents$);
    const preview = get(sessionOutputPreview$);
    if (localEvents.length === 0 && preview === undefined) {
      return persisted;
    }
    const ids = get(persistedIds$);
    const events: ChatEvent[] = [...persisted];
    for (const {
      event,
      optimisticUserMessageAssociation,
      failedRequest,
    } of localEvents) {
      if (!ids.has(event.id)) {
        events.push(
          failedRequest || optimisticUserMessageAssociation === undefined
            ? event
            : { ...event, optimisticUserMessageAssociation },
        );
      }
    }
    if (preview !== undefined && !ids.has(preview.id)) {
      events.push(preview);
    }
    return events;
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
  return {
    localInputIds$,
    feedbackHistory,
    chatEvents$,
    persistentChatEvents$,
    persistedIds$,
    terminatedRunIds$,
    hasOptimisticUserMessage$,
    appendOptimisticEvent$,
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.persistentChatEvents$
export function createChatEventStorageSignals({
  threadId,
}: {
  threadId: string;
}) {
  const { localInputIds$, feedbackHistory, ...events } =
    createChatEventBuffers(threadId);
  const { persistentChatEvents$, chatEvents$ } = events;
  const dataKey: ChatEventDataKey = { kind: "chat-event", threadId };
  const read$ = command(
    async (
      { get, set },
      source: "cache-only" | SyncChatEventsOptions | undefined,
      signal: AbortSignal,
    ) => {
      const cache = source === "cache-only";
      if (cache) {
        // Keep first-send lineage before cache reconciliation.
        set(feedbackHistory.captureLocalInputs$, get(localInputIds$));
      }
      signal.throwIfAborted();
      // An earlier refresh may have populated the cache. Only catch-up can
      // establish that the realtime sequence watermark has been reached.
      const rows = await set(
        queryChatEventDatabase$,
        {
          dataKey,
          afterSeqId: cache
            ? null
            : (get(persistentChatEvents$).at(-1)?.seqId ?? null),
          consistency: cache ? "cache-only" : "catch-up",
          ...(!cache && source?.syncThroughSeqId !== undefined
            ? { syncThroughSeqId: source.syncThroughSeqId }
            : {}),
        },
        signal,
      );
      signal.throwIfAborted();
      const persistentEvents = get(persistentChatEvents$);
      if (!rows.length) {
        if (!cache) {
          set(feedbackHistory.captureInitialHistory$, persistentEvents);
        }
        return;
      }

      const events = rows.map(storedChatEvent);
      const { merged, serverIds, completedRunIds, clearSessionOutputPreview } =
        mergeEvents(persistentEvents, events);
      if (!cache) {
        set(feedbackHistory.captureInitialHistory$, merged);
        reportNewCompletedRuns(persistentEvents, completedRunIds);
        if (
          hasNewInsufficientCreditsRejection({
            persistentEvents,
            events,
            pendingUserMessageIds: new Set(get(localInputIds$)),
          })
        ) {
          set(reloadBillingStatus$);
        }
      }
      set(persistentChatEvents$, merged);
      set(reconcileOptimisticChatEvents$, {
        threadId,
        serverIds,
        clearSessionOutputPreview,
      });
      await set(notifyChatEventsChanged$, chatEvents$, signal);
      if (!cache) {
        signal.throwIfAborted();
      }
    },
  );
  const initializeIndexedDbEvents$ = command(({ set }, signal: AbortSignal) => {
    return set(read$, "cache-only", signal);
  });
  const syncRemoteEvents$ = command(
    (
      { set },
      options: SyncChatEventsOptions | undefined,
      signal: AbortSignal,
    ) => {
      return set(read$, options, signal);
    },
  );

  return {
    ...events,
    newResponseRunIds$: feedbackHistory.newResponseRunIds$,
    initializeIndexedDbEvents$,
    syncRemoteEvents$,
  };
}
