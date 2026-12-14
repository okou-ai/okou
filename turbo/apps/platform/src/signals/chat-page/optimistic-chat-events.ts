import { command, computed, state } from "ccstate";
import type { UserMessageRequest } from "./send-user-message.ts";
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
  readonly failedRequest?: UserMessageRequest;
}

export function createOptimisticChatEventEntry(
  input: OptimisticChatEventInput,
): OptimisticChatEventEntry {
  return { ...input };
}

const localChatEvents$ = state<OptimisticChatEventEntry[]>([]);

export const appendOptimisticSessionOutput$ = command(
  (
    { get, set },
    chunk: SessionOutputDelta,
    persistedIds: ReadonlySet<string>,
  ): boolean => {
    if (persistedIds.has(chunk.eventId)) {
      return false;
    }
    const entries = get(localChatEvents$);
    const existing = entries.find((entry) => {
      return (
        entry.threadId === chunk.threadId && entry.event.id === chunk.eventId
      );
    });
    if (existing) {
      if (
        existing.event.eventType !== "output.message" ||
        existing.event.runId !== chunk.runId ||
        chunk.chunkIndex === 0
      ) {
        return false;
      }
      set(
        localChatEvents$,
        entries.map((entry) => {
          return entry === existing
            ? {
                ...entry,
                event: {
                  ...existing.event,
                  content: existing.event.content + chunk.delta,
                },
              }
            : entry;
        }),
      );
      return true;
    }
    if (chunk.chunkIndex !== 0) {
      return false;
    }
    set(localChatEvents$, [
      ...entries,
      {
        threadId: chunk.threadId,
        event: {
          id: chunk.eventId,
          threadId: chunk.threadId,
          runId: chunk.runId,
          runEventId: chunk.runEventId,
          eventType: "output.message",
          content: chunk.delta,
          createdAt: chunk.createdAt,
        },
      },
    ]);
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
    { set },
    {
      threadId,
      serverIds,
      completedRunIds,
    }: {
      readonly threadId: string;
      readonly serverIds: ReadonlySet<string>;
      readonly completedRunIds: ReadonlySet<string>;
    },
  ) => {
    set(localChatEvents$, (prev) => {
      return prev.filter((entry) => {
        if (entry.threadId !== threadId) {
          return true;
        }
        const { event } = entry;
        const isCompletedRunPreview =
          event.eventType === "output.message" &&
          event.runId !== undefined &&
          completedRunIds.has(event.runId);
        return !serverIds.has(event.id) && !isCompletedRunPreview;
      });
    });
  },
);
