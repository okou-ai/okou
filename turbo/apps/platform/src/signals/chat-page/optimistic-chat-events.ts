import { command, computed, state } from "ccstate";
import type { UserMessageRequest } from "./send-raw-event.ts";
import type { SessionOutputDelta } from "@okouai/api-contracts/contracts/realtime";
import {
  INSTANT_PREVIEW_ID,
  type ChatEvent,
  type OptimisticChatEvent,
  type OptimisticUserMessageAssociation,
} from "./chat-event-types.ts";

export interface OptimisticChatEventInput {
  threadId: string;
  event: OptimisticChatEvent;
  optimisticUserMessageAssociation?: OptimisticUserMessageAssociation;
}

// One ordered local buffer keeps a bubble in place as it moves between
// sending and retryable. A persistent match retires either state by id.
export interface OptimisticChatEventEntry extends OptimisticChatEventInput {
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
> & { readonly instantInputId?: string };

const localChatEvents$ = state<OptimisticChatEventEntry[]>([]);
// Each thread holds at most one live streaming preview. A new preview's
// chunk zero replaces it, and persisted output or terminal run events clear it.
const sessionOutputPreviews$ = state<ReadonlyMap<string, SessionOutputPreview>>(
  new Map(),
);

// Reserve the slot synchronously, before even the first byte can race a
// real delta or terminal event. Late fragments cannot re-create a slot.
export const beginInstantPreview$ = command(
  ({ get, set }, threadId: string, inputId: string, createdAt: string) => {
    const previews = get(sessionOutputPreviews$);
    if (previews.get(threadId)?.runId !== undefined) {
      return false;
    }
    const next = new Map(previews);
    next.set(threadId, {
      id: INSTANT_PREVIEW_ID,
      instantInputId: inputId,
      threadId,
      eventType: "output.message",
      content: "",
      createdAt,
    });
    set(sessionOutputPreviews$, next);
    return true;
  },
);

export const appendInstantPreview$ = command(
  ({ get, set }, threadId: string, inputId: string, delta: string) => {
    const previews = get(sessionOutputPreviews$);
    const current = previews.get(threadId);
    if (current?.instantInputId !== inputId) {
      return false;
    }
    set(
      sessionOutputPreviews$,
      new Map(previews).set(threadId, {
        ...current,
        content: current.content + delta,
      }),
    );
    return true;
  },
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
  ({ get, set }, eventId: string) => {
    const entries = get(localChatEvents$);
    const failed = entries.find((entry) => {
      return entry.event.id === eventId;
    });
    if (!failed?.failedRequest) {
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
    const preview = get(sessionOutputPreviews$).get(threadId);
    // A failed input can be retried with the same ID or confirmed by a
    // delayed server event. Keep its reply until the stream is superseded.
    if (
      preview?.instantInputId &&
      (!preview.content ||
        get(userMessageDelivery$).get(preview.instantInputId) === "failed")
    ) {
      return undefined;
    }
    return preview;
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
      incoming,
      serverIds,
      clearSessionOutputPreview,
    }: {
      readonly threadId: string;
      readonly incoming: readonly ChatEvent[];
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
      (clearSessionOutputPreview ||
        serverIds.has(preview.id) ||
        (preview.instantInputId !== undefined &&
          incoming.some((event) => {
            return (
              event.eventType === "input.rejected" &&
              (event.id === preview.instantInputId ||
                event.revokesEventId === preview.instantInputId)
            );
          })))
    ) {
      const next = new Map(previews);
      next.delete(threadId);
      set(sessionOutputPreviews$, next);
    }
  },
);
