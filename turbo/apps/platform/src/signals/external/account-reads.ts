import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { rootSignal$ } from "../root-signal.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { sessionTokenExpired } from "../api-client-base.ts";
import { clerkResourceVersion$ } from "../auth.ts";
import {
  createDemandReader,
  createDeferredPromise,
  type DeferredPromise,
} from "../utils.ts";

interface AccountRead<T> {
  readonly demand: DeferredPromise<void>;
  readonly outcome: Promise<[PromiseSettledResult<T>]>;
}

/**
 * Prepare a shared read at bootstrap or invalidation. Only its first reader
 * wakes the command, so pages that don't use this data pay no network cost.
 * The command keeps the app lifetime even when the first page unmounts.
 */
export function createAccountRead<T>(
  load$: Command<Promise<T>, [AbortSignal]>,
) {
  const pending$ = state<AccountRead<T> | null>(null);
  const loadOnDemand$ = command(
    async ({ set }, demand: Promise<void>, signal: AbortSignal) => {
      await demand;
      signal.throwIfAborted();
      return set(load$, signal);
    },
  );

  const prepare$ = command(({ get, set }) => {
    const pending = get(pending$);
    if (pending && !pending.demand.settled()) {
      return;
    }
    const signal = get(rootSignal$);
    const demand = createDeferredPromise<void>(signal);
    // Root disposal also rejects idle operations. Observe them immediately
    // and propagate the outcome to every reader of this revision.
    const outcome = Promise.allSettled([
      set(loadOnDemand$, demand.promise, signal),
    ]);
    set(pending$, { demand, outcome });
  });

  const data$ = computed(async (get): Promise<T> => {
    const pending = get(pending$);
    if (!pending) {
      throw new Error("Account reads require application bootstrap");
    }
    if (!pending.demand.settled()) {
      pending.demand.resolve();
    }
    const [outcome] = await pending.outcome;
    if (outcome.status === "rejected") {
      throw outcome.reason;
    }
    return outcome.value;
  });
  return { prepare$, data$ };
}

// An expired response alone opts into the next Clerk resource update. Ordinary
// profile refreshes must not evict successful reads or reset composer choices.
export function createSessionRead<
  T extends { status: number; headers: Headers; body: unknown },
>(
  load: (client: ApiClientFactory, signal: AbortSignal) => Promise<T>,
  revision$: Computed<number> | State<number>,
) {
  const open$ = createDemandReader(load);
  const reader$ = state<ReturnType<typeof open$.write> | null>(null);
  const setup$ = command(({ set }, signal: AbortSignal) => {
    set(reader$, set(open$, signal));
  });
  const data$ = computed(
    async (get): Promise<Extract<T, { status: 200 }>["body"]> => {
      get(revision$);
      const reader = get(reader$);
      if (!reader) {
        throw new Error("Session reads require application bootstrap");
      }
      const request = reader.request(get(apiClient$));
      const result = await accept(request, [200], undefined, {
        onUnauthorized(response) {
          if (sessionTokenExpired(response)) {
            get(clerkResourceVersion$);
          }
        },
      });
      return result.body;
    },
  );
  return { setup$, data$ };
}
