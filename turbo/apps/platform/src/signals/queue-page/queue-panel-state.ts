import { resetSignal } from "../utils.ts";
import { panelSearchParams$, updatePanelParams$ } from "../route.ts";
import { command, computed, state } from "ccstate";

const capacityDialog$ = state<AbortSignal | null>(null);
const resetCapacity$ = resetSignal();

export const CONCURRENCY_QUANTITY_MIN = 1;
export const CONCURRENCY_QUANTITY_MAX = 1000;

const internalConcurrencyQuantity$ = state<number | null>(
  CONCURRENCY_QUANTITY_MIN,
);

export const queuePanelOpen$ = computed((get) => {
  return get(panelSearchParams$).get("pnl_type") === "queue";
});

export { capacityDialog$ as computerCapacityDialog$ };

export const concurrencyQuantity$ = computed((get) => {
  return get(internalConcurrencyQuantity$);
});

function clampConcurrencyQuantity(quantity: number): number {
  return Math.min(
    CONCURRENCY_QUANTITY_MAX,
    Math.max(CONCURRENCY_QUANTITY_MIN, quantity),
  );
}

export const setConcurrencyQuantity$ = command(
  ({ set }, quantity: number | null) => {
    if (quantity === null) {
      set(internalConcurrencyQuantity$, null);
      return;
    }
    if (!Number.isInteger(quantity)) {
      return;
    }
    set(internalConcurrencyQuantity$, clampConcurrencyQuantity(quantity));
  },
);

export const openComputerCapacityDialog$ = command(
  ({ set }, section: AbortSignal) => {
    section.throwIfAborted();
    const signal = set(resetCapacity$, section);
    set(internalConcurrencyQuantity$, CONCURRENCY_QUANTITY_MIN);
    set(capacityDialog$, signal);
    signal.addEventListener(
      "abort",
      () => {
        set(capacityDialog$, null);
      },
      { once: true },
    );
  },
);

export const closeComputerCapacityDialog$ = command(({ set }) => {
  set(resetCapacity$);
});

export const closeQueuePanel$ = command(({ get, set }) => {
  set(closeComputerCapacityDialog$);
  if (get(queuePanelOpen$)) {
    set(updatePanelParams$, new URLSearchParams());
  }
});
