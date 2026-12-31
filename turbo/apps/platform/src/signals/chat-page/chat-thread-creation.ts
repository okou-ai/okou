import { command, state, type Command } from "ccstate";
import {
  createDeferredPromise,
  type DeferredPromise,
  detach,
  Reason,
} from "../utils.ts";
import {
  finishThreadCreation$,
  isAwaitingThreadCreation$,
} from "./optimistic-chat-events.ts";

// The retryable message owns the creation flag. Only a mounted draft has
// work to resume. A rejected POST never leaves a pending promise behind.
interface DraftStart {
  readonly id: string;
  readonly start$: Command<Promise<void>, [AbortSignal]>;
  readonly signal: AbortSignal;
}

const mounted$ = state<readonly DraftStart[]>([]);

// Only a live POST can release a pin. Failed messages keep awaitingCreation
// for retry, but a retry must never replay a previous attempt's pin.
const creating$ = state<ReadonlyMap<string, DeferredPromise<boolean> | null>>(
  new Map(),
);

export const startThreadCreation$ = command(({ get, set }, id: string) => {
  set(creating$, new Map(get(creating$)).set(id, null));
});

export const finishPinWait$ = command(
  ({ get, set }, id: string, created: boolean) => {
    const attempts = new Map(get(creating$));
    const pin = attempts.get(id);
    attempts.delete(id);
    set(creating$, attempts);
    if (pin && !pin.settled()) {
      pin.resolve(created);
    }
  },
);

export const waitToPinThread$ = command(
  ({ get, set }, id: string, signal: AbortSignal) => {
    const previous = get(creating$).get(id);
    if (previous === undefined) {
      return !set(isAwaitingThreadCreation$, id);
    }
    // Keep only the latest intent for this chat. Each caller owns its own edit.
    if (previous && !previous.settled()) {
      previous.resolve(false);
    }
    const pin = createDeferredPromise<boolean>(signal);
    set(creating$, new Map(get(creating$)).set(id, pin));
    return pin.promise;
  },
);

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

export const confirmThreadCreation$ = command(({ get, set }, id: string) => {
  if (!set(isAwaitingThreadCreation$, id)) {
    return;
  }
  set(finishThreadCreation$, id);
  const mounted = get(mounted$);
  set(
    mounted$,
    mounted.filter((entry) => {
      return entry.id !== id;
    }),
  );
  for (const entry of mounted) {
    if (entry.id === id && !entry.signal.aborted) {
      // Ably startup belongs to the pane and must not delay message delivery.
      detach(
        set(entry.start$, entry.signal),
        Reason.Daemon,
        "created thread draft",
      );
    }
  }
});
