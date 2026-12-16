import { command, computed, state } from "ccstate";
import { pageVersion$ } from "../page-signal.ts";
import { searchParams$, replaceSearchParams$ } from "../route.ts";

const internalQueuePanel$ = state<
  "drawer" | { readonly computersPage: number } | null
>(null);

export const CONCURRENCY_QUANTITY_MIN = 1;
export const CONCURRENCY_QUANTITY_MAX = 1000;

const internalConcurrencyQuantity$ = state<number | null>(
  CONCURRENCY_QUANTITY_MIN,
);

export const queueDrawerOpen$ = computed((get) => {
  return get(internalQueuePanel$) === "drawer";
});

export const computerCapacityDialogOpen$ = computed((get) => {
  const panel = get(internalQueuePanel$);
  return panel !== "drawer" && panel?.computersPage === get(pageVersion$);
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

export const openComputerCapacityDialog$ = command(({ get, set }) => {
  set(internalConcurrencyQuantity$, CONCURRENCY_QUANTITY_MIN);
  set(internalQueuePanel$, { computersPage: get(pageVersion$) });
});

export const openQueueDrawer$ = command(({ get, set }) => {
  set(internalConcurrencyQuantity$, CONCURRENCY_QUANTITY_MIN);
  set(internalQueuePanel$, "drawer");
  const next = new URLSearchParams(get(searchParams$));
  if (!next.has("queue")) {
    next.set("queue", "1");
    set(replaceSearchParams$, next);
  }
});

export const closeQueuePanel$ = command(({ get, set }) => {
  const drawer = get(queueDrawerOpen$);
  set(internalQueuePanel$, null);
  if (!drawer) {
    return;
  }
  const next = new URLSearchParams(get(searchParams$));
  if (next.has("queue")) {
    next.delete("queue");
    set(replaceSearchParams$, next);
  }
});
