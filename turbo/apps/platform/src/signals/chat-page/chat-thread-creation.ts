import { command, state, type Command } from "ccstate";
import { detach, Reason } from "../utils.ts";
import {
  finishThreadCreation$,
  isAwaitingThreadCreation$,
  pendingThreadCreation$,
} from "./optimistic-chat-events.ts";

// The retryable message owns the creation request. Only a mounted draft has
// work to resume. A rejected POST never leaves a pending promise behind.
interface DraftStart {
  readonly id: string;
  readonly start$: Command<Promise<void>, [AbortSignal]>;
  readonly signal: AbortSignal;
}

const mounted$ = state<readonly DraftStart[]>([]);

export const deferDraftUntilCreated$ = command(
  (
    { get, set },
    id: string,
    start$: DraftStart["start$"],
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    if (!set(isAwaitingThreadCreation$, id)) {
      return false;
    }
    const entry = { id, start$, signal };
    set(mounted$, [...get(mounted$), entry]);
    signal.addEventListener(
      "abort",
      () => {
        if (get(mounted$).includes(entry)) {
          set(
            mounted$,
            get(mounted$).filter((item) => {
              return item !== entry;
            }),
          );
        }
      },
      { once: true },
    );
    return true;
  },
);

export const confirmThreadCreation$ = command(
  ({ get, set }, id: string, visible: boolean) => {
    const creation = set(pendingThreadCreation$, id);
    if (!creation) {
      return;
    }
    set(creation.confirm$, id);
    set(finishThreadCreation$, id);
    if (!creation.realtime) {
      return;
    }
    const mounted = get(mounted$);
    set(
      mounted$,
      mounted.filter((entry) => {
        return entry.id !== id;
      }),
    );
    for (const entry of mounted) {
      if (visible && entry.id === id && !entry.signal.aborted) {
        // Ably startup belongs to the pane and must not delay message delivery.
        detach(
          set(entry.start$, entry.signal),
          Reason.Daemon,
          "created thread draft",
        );
      }
    }
  },
);
