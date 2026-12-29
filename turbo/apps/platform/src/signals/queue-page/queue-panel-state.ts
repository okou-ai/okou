import { onRef } from "../utils.ts";
import { panelSearchParams$, updatePanelParams$ } from "../route.ts";
import { command, computed, state } from "ccstate";

const capacityDialogOpen$ = state(false);

export const CONCURRENCY_QUANTITY_MIN = 1;
export const CONCURRENCY_QUANTITY_MAX = 1000;

const internalConcurrencyQuantity$ = state<number | null>(
  CONCURRENCY_QUANTITY_MIN,
);

export const queuePanelOpen$ = computed((get) => {
  return get(panelSearchParams$).get("pnl_type") === "queue";
});

export const computerCapacityDialogOpen$ = computed((get) => {
  return get(capacityDialogOpen$);
});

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

export const resetQueueQuantity$ = command(({ set }) => {
  set(internalConcurrencyQuantity$, CONCURRENCY_QUANTITY_MIN);
});
export const openComputerCapacityDialog$ = command(({ set }) => {
  set(resetQueueQuantity$);
  set(capacityDialogOpen$, true);
});
export const closeComputerCapacityDialog$ = command(({ set }) => {
  set(capacityDialogOpen$, false);
  set(resetQueueQuantity$);
});

export const closeQueuePanel$ = command(({ get, set }) => {
  set(closeComputerCapacityDialog$);
  if (get(queuePanelOpen$)) {
    set(updatePanelParams$, new URLSearchParams());
  }
});

export const capacityTriggerRef$ = onRef(
  command(({ get, set }, _button: HTMLButtonElement, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        if (get(capacityDialogOpen$)) {
          set(closeComputerCapacityDialog$);
        }
      },
      { once: true },
    );
  }),
);
