import { command, computed, state } from "ccstate";
import { pageVersion$ } from "../page-signal.ts";
import { searchParams$ } from "../route.ts";
import { changePanel$ } from "../chat-page/panel-location.ts";

const capacityDialogPage$ = state<number | null>(null);

export const CONCURRENCY_QUANTITY_MIN = 1;
export const CONCURRENCY_QUANTITY_MAX = 1000;

const internalConcurrencyQuantity$ = state<number | null>(
  CONCURRENCY_QUANTITY_MIN,
);

export const queuePanelOpen$ = computed((get) => {
  return get(searchParams$).get("panel") === "queue";
});

export const computerCapacityDialogOpen$ = computed((get) => {
  return get(capacityDialogPage$) === get(pageVersion$);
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
export const openComputerCapacityDialog$ = command(({ get, set }) => {
  set(resetQueueQuantity$);
  set(capacityDialogPage$, get(pageVersion$));
});

export const closeQueuePanel$ = command(({ get, set }) => {
  set(capacityDialogPage$, null);
  if (get(queuePanelOpen$)) {
    set(changePanel$, null);
  }
});
