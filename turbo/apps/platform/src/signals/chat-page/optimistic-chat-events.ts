import { command, computed, state } from "ccstate";
import type { ThreadCreation, UserMessageRequest } from "./send-raw-event.ts";
import type { SessionOutputDelta } from "@okouai/api-contracts/contracts/realtime";
import type {
  OptimisticChatEvent,
  OptimisticUserMessageAssociation,
} from "./chat-event-types.ts";

export interface OptimisticChatEventInput {
  threadId: string;
  event: OptimisticChatEvent;
  optimisticUserMessageAssociation?: OptimisticUserMessageAssociation;
}

// One ordered local buffer keeps a bubble in place as it moves between
// sending and retryable. A persistent match retires either state by id.
export interface OptimisticChatEventEntry extends OptimisticChatEventInput {
  readonly creation?: ThreadCreation;
  readonly failedRequest?: UserMessageRequest;
}

export function createOptimisticChatEventEntry(
  input: OptimisticChatEventInput,
): OptimisticChatEventEntry {
  return { ...input };
}

type SessionOutputPreview = Extract<
  OptimisticChatEvent,
  { readonly eventType: "output.message" }
>;

const localChatEvents$ = state<OptimisticChatEventEntry[]>([]);
// Each thread holds at most one live streaming preview. A new preview's
// chunk zero replaces it, and persisted output or terminal run events clear it.
const sessionOutputPreviews$ = state<ReadonlyMap<string, SessionOutputPreview>>(
  new Map(),
);

export const appendOptimisticSessionOutput$ = command(
  (
    { get, set },
    chunk: SessionOutputDelta,
    persistedIds: ReadonlySet<string>,
  ): boolean => {
    if (persistedIds.has(chunk.eventId)) {
      return false;
    }
    const previews = get(sessionOutputPreviews$);
    const existing = previews.get(chunk.threadId);
    if (existing?.id === chunk.eventId) {
      if (existing.runId !== chunk.runId || chunk.chunkIndex === 0) {
        return false;
      }
      const next = new Map(previews);
      next.set(chunk.threadId, {
        ...existing,
        content: existing.content + chunk.delta,
      });
      set(sessionOutputPreviews$, next);
      return true;
    }
    if (chunk.chunkIndex !== 0) {
      return false;
    }
    const next = new Map(previews);
    next.set(chunk.threadId, {
      id: chunk.eventId,
      threadId: chunk.threadId,
      runId: chunk.runId,
      runEventId: chunk.runEventId,
      eventType: "output.message",
      content: chunk.delta,
      createdAt: chunk.createdAt,
    });
    set(sessionOutputPreviews$, next);
    return true;
  },
);

export const userMessageDelivery$ = computed((get) => {
  const delivery = new Map<string, "sending" | "failed">();
  for (const entry of get(localChatEvents$)) {
    if (entry.optimisticUserMessageAssociation !== undefined) {
      delivery.set(entry.event.id, entry.failedRequest ? "failed" : "sending");
    }
  }
  return delivery;
});

// Both draft sync and first-input retries depend on the same outstanding
// creation. Either the list or the HTTP response can settle it first.
export const pendingThreadCreation$ = command(({ get }, id: string) => {
  return get(localChatEvents$).find((entry) => {
    return entry.threadId === id && entry.creation;
  })?.creation;
});

export const isAwaitingThreadCreation$ = command(({ set }, id: string) => {
  return set(pendingThreadCreation$, id)?.realtime === true;
});

export const finishThreadCreation$ = command(({ set }, id: string) => {
  set(localChatEvents$, (entries) => {
    return entries.map((entry) => {
      return entry.threadId === id && entry.creation
        ? { ...entry, creation: undefined }
        : entry;
    });
  });
});

export const markUserMessageFailed$ = command(
  ({ set }, request: UserMessageRequest) => {
    // The stream can confirm the event before its POST rejects. Only transition
    // an existing entry, never recreate an already reconciled message.
    set(localChatEvents$, (entries) => {
      return entries.map((entry) => {
        return entry.event.id === request.body.clientEventId
          ? { ...entry, failedRequest: request }
          : entry;
      });
    });
  },
);

export const takeFailedUserMessage$ = command(
  ({ get, set }, eventId: string, inFlight: ReadonlySet<string>) => {
    const entries = get(localChatEvents$);
    const failed = entries.find((entry) => {
      return entry.event.id === eventId;
    });
    if (!failed?.failedRequest || inFlight.has(failed.threadId)) {
      return;
    }
    const { failedRequest, ...sending } = failed;
    set(
      localChatEvents$,
      entries.map((entry) => {
        return entry === failed ? sending : entry;
      }),
    );
    return failedRequest;
  },
);

export function createOptimisticChatEventsForThread(threadId: string) {
  return computed((get): OptimisticChatEventEntry[] => {
    return get(localChatEvents$).filter((entry) => {
      return entry.threadId === threadId;
    });
  });
}

export function createSessionOutputPreviewForThread(threadId: string) {
  return computed((get): SessionOutputPreview | undefined => {
    return get(sessionOutputPreviews$).get(threadId);
  });
}

export const appendOptimisticChatEvent$ = command(
  ({ set }, entry: OptimisticChatEventEntry) => {
    set(localChatEvents$, (prev) => {
      const next = prev.filter((item) => {
        return item.event.id !== entry.event.id;
      });
      return [...next, entry];
    });
  },
);

export const reconcileOptimisticChatEvents$ = command(
  (
    { get, set },
    {
      threadId,
      serverIds,
      clearSessionOutputPreview,
    }: {
      readonly threadId: string;
      readonly serverIds: ReadonlySet<string>;
      readonly clearSessionOutputPreview: boolean;
    },
  ) => {
    const entries = get(localChatEvents$);
    if (
      entries.some((entry) => {
        return entry.threadId === threadId && serverIds.has(entry.event.id);
      })
    ) {
      set(
        localChatEvents$,
        entries.filter((entry) => {
          return entry.threadId !== threadId || !serverIds.has(entry.event.id);
        }),
      );
    }
    const previews = get(sessionOutputPreviews$);
    const preview = previews.get(threadId);
    if (
      preview !== undefined &&
      (clearSessionOutputPreview || serverIds.has(preview.id))
    ) {
      const next = new Map(previews);
      next.delete(threadId);
      set(sessionOutputPreviews$, next);
    }
  },
);
