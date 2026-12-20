import { command, state } from "ccstate";
import { createDeferredPromise, type DeferredPromise } from "../utils.ts";
import { rootSignal$ } from "../root-signal.ts";

// The pane can open before POST /chat-threads returns. Its receipt is
// independent of both message delivery and sidebar event reconciliation.
const pending$ = state<ReadonlyMap<string, DeferredPromise<void>>>(new Map());

export const beginThreadCreation$ = command(({ get, set }, id: string) => {
  const pending = get(pending$);
  // A retry of the same client identity completes the original wait.
  if (pending.has(id)) {
    return;
  }
  const receipt = createDeferredPromise<void>(get(rootSignal$));
  set(pending$, new Map(pending).set(id, receipt));
});

export const confirmThreadCreation$ = command(({ get, set }, id: string) => {
  const pending = get(pending$);
  const receipt = pending.get(id);
  if (!receipt) {
    return;
  }
  const next = new Map(pending);
  next.delete(id);
  set(pending$, next);
  receipt.resolve();
});

export const waitForThreadCreation$ = command(
  async ({ get }, id: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const receipt = get(pending$).get(id);
    if (receipt) {
      await receipt.promise;
      signal.throwIfAborted();
    }
  },
);
