import { command, state, type Command, type State } from "ccstate";

export interface SyncChatEventsOptions {
  readonly syncThroughSeqId?: number;
}

type SyncChatEventsCommand = Command<
  Promise<void>,
  [SyncChatEventsOptions | undefined, AbortSignal]
>;

interface Registration<Handler> {
  readonly handler: Handler;
  readonly owner: AbortSignal;
}

export type ChatEventRegistrations<Key, Handler> = ReadonlyMap<
  Key,
  readonly Registration<Handler>[]
>;

/** Each mount owns its registration, including repeated uses of the same handler. */
export function createChatEventRegistration<Key, Handler>(
  registrations$: State<ChatEventRegistrations<Key, Handler>>,
) {
  return command(
    ({ get, set }, key: Key, handler: Handler, signal: AbortSignal): void => {
      signal.throwIfAborted();
      const registration = { handler, owner: signal };
      const next = new Map(get(registrations$));
      next.set(key, [...(next.get(key) ?? []), registration]);
      set(registrations$, next);
      signal.addEventListener(
        "abort",
        () => {
          set(registrations$, (current) => {
            const remaining = current.get(key)!.filter((item) => {
              return item !== registration;
            });
            const updated = new Map(current);
            if (remaining.length) {
              updated.set(key, remaining);
            } else {
              updated.delete(key);
            }
            return updated;
          });
        },
        { once: true },
      );
    },
  );
}

const registrations$ = state<
  ChatEventRegistrations<string, SyncChatEventsCommand>
>(new Map());
export const registerActiveChatEventSignals$ =
  createChatEventRegistration(registrations$);

export const syncActiveChatEvents$ = command(
  async (
    { get, set },
    threadId: string,
    options: SyncChatEventsOptions | undefined,
    signal: AbortSignal,
  ): Promise<void> => {
    const registrations = get(registrations$).get(threadId) ?? [];
    await Promise.all(
      registrations.map(({ handler, owner }) => {
        return set(handler, options, AbortSignal.any([owner, signal]));
      }),
    );
    signal.throwIfAborted();
  },
);
