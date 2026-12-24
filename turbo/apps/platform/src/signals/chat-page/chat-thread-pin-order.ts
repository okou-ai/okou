import { command, computed } from "ccstate";
import { chatThreadPinOrderContract } from "@okouai/api-contracts/client/chat-threads";
import { moveChatThreadPinOrder } from "@okouai/core/chat-thread-pin-order";
import { apiClient$ } from "../api-client.ts";
import { currentChatThreadList$ } from "../chat-thread-list.ts";
import { accept } from "../../lib/accept.ts";
import { chatThreadFilter$ } from "../okou-page/chat-thread-filter.ts";
import {
  pendingChatThreadActions$,
  reportPendingChatDeletion$,
} from "./chat-thread-submission.ts";
import {
  eventDrivenChatThreads$,
  registerOptimisticChatThreadEvent$,
} from "./chat-thread-event-sourcing.ts";

export const pinnedThreadReorderEnabled$ = computed((get) => {
  return get(chatThreadFilter$) === "unarchived";
});

interface PinMove {
  readonly threadId: string;
  readonly targetId: string;
  readonly side: "before" | "after";
  /** The Project whose chats list the pin, or null outside Projects. */
  readonly projectId: string | null;
}

const movePinnedThread$ = command(
  async ({ get, set }, move: PinMove, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (!get(pinnedThreadReorderEnabled$)) {
      return;
    }
    const threads = get(eventDrivenChatThreads$);
    const thread = threads.find((item) => {
      return item.id === move.threadId;
    });
    if (!thread) {
      return;
    }
    // Each Project and the top-level member list have independent pin ranks.
    const ranked = threads.filter((item) => {
      return item.projectId === move.projectId;
    });
    const pinOrders = new Map(
      moveChatThreadPinOrder(
        ranked,
        move.threadId,
        move.targetId,
        move.side,
      ).map((update) => {
        return [update.threadId, update.pinOrder] as const;
      }),
    );
    // Equal ranks can require updating neighbors too. Check every affected
    // chat before changing any rank locally or sending a partial reorder.
    const pending = get(pendingChatThreadActions$);
    for (const threadId of pinOrders.keys()) {
      if (pending.has(threadId)) {
        set(reportPendingChatDeletion$, threadId);
        return;
      }
    }
    const reranked = ranked.flatMap((item) => {
      const pinOrder = pinOrders.get(item.id);
      return pinOrder === undefined
        ? []
        : [{ thread: item, pinOrder, eventId: crypto.randomUUID() }];
    });
    for (const update of reranked) {
      set(registerOptimisticChatThreadEvent$, {
        id: update.eventId,
        kind: "sort_touched",
        chatThreadId: update.thread.id,
        pinOrder: update.pinOrder,
      });
    }
    const client = get(apiClient$)(chatThreadPinOrderContract);
    await Promise.all(
      reranked.map((update) => {
        return accept(
          client.reorder({
            params: { id: update.thread.id },
            body: { pinOrder: update.pinOrder, eventId: update.eventId },
            fetchOptions: { signal },
          }),
          [204],
        );
      }),
    );
    signal.throwIfAborted();
  },
);

export const stepPinnedThread$ = command(
  async (
    { get, set },
    threadId: string,
    direction: -1 | 1,
    signal: AbortSignal,
  ) => {
    const list = await get(currentChatThreadList$);
    signal.throwIfAborted();
    // A pin steps over the pins listed with it: the other chats of its
    // Project, or else the chats outside Projects.
    const projectThreads = await get(list.projectThreads$);
    signal.throwIfAborted();
    const projectId =
      projectThreads.find((item) => {
        return item.id === threadId;
      })?.projectId ?? null;
    const listed =
      projectId === null
        ? await get(list.threads$)
        : projectThreads.filter((item) => {
            return item.projectId === projectId;
          });
    signal.throwIfAborted();
    const pins = listed.filter((item) => {
      return item.pinnedAt !== null;
    });
    const index = pins.findIndex((item) => {
      return item.id === threadId;
    });
    if (index === -1) {
      return;
    }
    const target = pins[index + direction];
    if (target) {
      await set(
        movePinnedThread$,
        {
          threadId,
          targetId: target.id,
          side: direction < 0 ? "before" : "after",
          projectId,
        },
        signal,
      );
    }
  },
);
