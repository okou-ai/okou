import { command, computed, state, type Command } from "ccstate";
import { rootSignal$ } from "../root-signal.ts";
import { createDeferredPromise, type DeferredPromise } from "../utils.ts";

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
