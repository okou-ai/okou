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
    await set(handler.command$, signal);
    signal.throwIfAborted();
  },
);

export const notifyChatEventsChanged$ = command(
  async (
    { get, set },
    events$: ChatEventsSignal,
    signal: AbortSignal,
  ): Promise<void> => {
    const registrations = get(registrations$).get(events$) ?? [];
    const completions = await Promise.allSettled(
      registrations.map(({ handler, owner }) => {
        return set(
          invokeChatEventChangeHandler$,
          handler,
          AbortSignal.any([owner, signal]),
        );
      }),
    );
    signal.throwIfAborted();
    // An unmounted listener retires only its own delivery. A notification
    // owner cancellation or a failed live listener still stops the caller.
    for (const [index, completion] of completions.entries()) {
      if (completion.status === "rejected") {
        const owner = registrations[index]!.owner;
        if (!owner.aborted || completion.reason !== owner.reason) {
          throw completion.reason;
        }
      }
    }
  },
);
