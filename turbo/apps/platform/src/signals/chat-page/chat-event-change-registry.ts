import {
  createChatEventRegistration,
  type ChatEventRegistrations,
} from "./chat-event-signal-registry.ts";
import { state, command, type Command, type Computed } from "ccstate";
import type { ChatEvent } from "./chat-event-types.ts";

type ChatEventsSignal = Computed<ChatEvent[]>;

export type ChatEventChangeHandler =
  | {
      readonly command$: Command<Promise<void>, [AbortSignal]>;
    }
  | {
      // Synchronous listeners may start background work with the registration's
      // captured owner signal, independent of the notification's shorter lifetime.
      readonly callback: () => void;
    };

const registrations$ = state<
  ChatEventRegistrations<ChatEventsSignal, ChatEventChangeHandler>
>(new Map());
export const registerChatEventChangeHandler$ =
  createChatEventRegistration(registrations$);

const invokeChatEventChangeHandler$ = command(
  async (
    { set },
    handler: ChatEventChangeHandler,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    if ("callback" in handler) {
      handler.callback();
      return;
    }
    const [completion] = await Promise.allSettled([
      set(handler.command$, signal),
    ]);
    if (signal.aborted) {
      return;
    }
    if (completion.status === "rejected") {
      throw completion.reason;
    }
  },
);

export const notifyChatEventsChanged$ = command(
  async (
    { get, set },
    events$: ChatEventsSignal,
    signal: AbortSignal,
  ): Promise<void> => {
    const registrations = get(registrations$).get(events$) ?? [];
    await Promise.all(
      registrations.map(({ handler, owner }) => {
        return set(
          invokeChatEventChangeHandler$,
          handler,
          AbortSignal.any([owner, signal]),
        );
      }),
    );
    signal.throwIfAborted();
  },
);

// Delivery and preview changes affect every mounted view of this thread,
// including a timeline mounted after an optimistic first send.
export const notifyThreadEventsChanged$ = command(
  async ({ get, set }, threadId: string, signal: AbortSignal) => {
    for (const events$ of get(registrations$).keys()) {
      if (get(events$).at(-1)?.threadId === threadId) {
        await set(notifyChatEventsChanged$, events$, signal);
        signal.throwIfAborted();
      }
    }
  },
);
