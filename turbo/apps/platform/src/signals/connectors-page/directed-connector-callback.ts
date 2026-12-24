import { command, computed, state } from "ccstate";
import {
  routeChatActionCallback$,
  runChatActionCallback$,
  type ChatActionCallback,
  type ChatActionCallbackIds,
} from "../chat-page/action-callback.ts";

interface CallbackAttempt {
  readonly callback: ChatActionCallback;
  readonly ids: ChatActionCallbackIds;
  readonly completed: boolean;
}

const attempt$ = state<CallbackAttempt | null>(null);

export const clearDirectedConnectorCallback$ = command(({ set }) => {
  set(attempt$, null);
});

function matchesCallback(
  previous: CallbackAttempt | null,
  callback: ChatActionCallback,
): previous is CallbackAttempt {
  return (
    previous !== null &&
    previous.callback.threadId === callback.threadId &&
    previous.callback.callbackPrompt === callback.callbackPrompt
  );
}

export const pendingDirectedConnectorCallback$ = computed((get) => {
  const callback = get(routeChatActionCallback$);
  if (!callback.threadId || !callback.callbackPrompt?.trim()) {
    return false;
  }
  const attempt = get(attempt$);
  return !matchesCallback(attempt, callback) || !attempt.completed;
});

/** Continue the requesting chat only after the directed action has completed. */
export const completeDirectedConnectorAction$ = command(
  async ({ get, set }, callback: ChatActionCallback, signal: AbortSignal) => {
    if (!callback.callbackPrompt || !callback.threadId) {
      return;
    }
    signal.throwIfAborted();
    const previous = get(attempt$);
    const attempt = matchesCallback(previous, callback)
      ? previous
      : {
          callback,
          ids: {
            clientEventId: crypto.randomUUID(),
            chatThreadSortEventId: crypto.randomUUID(),
          },
          completed: false,
        };
    if (attempt.completed) {
      return;
    }
    set(attempt$, attempt);
    await set(
      runChatActionCallback$,
      {
        threadId: callback.threadId,
        callbackPrompt: callback.callbackPrompt,
        callbackIds: attempt.ids,
      },
      signal,
    );
    signal.throwIfAborted();
    if (get(attempt$) === attempt) {
      set(attempt$, { ...attempt, completed: true });
    }
  },
);
