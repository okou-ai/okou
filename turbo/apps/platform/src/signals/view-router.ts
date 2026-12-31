import { command, computed, state, type Computed } from "ccstate";
import { useGet } from "ccstate-react";
import { onRef, resetSignal } from "./utils.ts";

interface ViewLifetime {
  readonly session: { readonly key: string };
  readonly signal: AbortSignal;
}

// The browser owns history. Each region owns only the lifetime of its current
// path. Search edits are observable without cancelling the mounted view.
export function createViewRouter<Type, Params, Navigate, Update>(route: {
  type$: Computed<Type>;
  pathParams$: Computed<Params>;
  searchParams$: Computed<URLSearchParams>;
  navigate$: Navigate;
  update$: Update;
}) {
  const current$ = state<ViewLifetime | null>(null);
  const reset$ = resetSignal();
  // Keep a distinct identity even when reloading the same path. Only commands
  // and the React lifetime provider need the region's cancellation signal.
  const session$ = computed((get) => {
    return get(current$)?.session ?? null;
  });
  const readSignal$ = command(({ get }) => {
    return get(current$)?.signal;
  });
  function useSignal() {
    return useGet(current$)?.signal;
  }
  const stop$ = command(({ get, set }) => {
    if (get(current$)) {
      set(reset$);
      set(current$, null);
    }
  });
  const setup$ = command(
    ({ get, set }, parent: AbortSignal, reload = false) => {
      parent.throwIfAborted();
      const key = JSON.stringify([get(route.type$), get(route.pathParams$)]);
      const previous = get(current$);
      if (
        !reload &&
        previous?.session.key === key &&
        !previous.signal.aborted
      ) {
        return { signal: previous.signal, changed: false };
      }
      const signal = set(reset$, parent);
      set(current$, { session: { key }, signal });
      return { signal, changed: true };
    },
  );
  return { ...route, session$, readSignal$, useSignal, setup$, stop$ };
}

export const revealViewTab$ = onRef(
  command((_context, button: HTMLElement, signal: AbortSignal) => {
    const reveal = () => {
      button.scrollIntoView({ block: "nearest", inline: "nearest" });
    };
    reveal();
    window.addEventListener("resize", reveal, { signal });
  }),
);

export function focusAfterTabClose(
  id: string,
  trigger: HTMLElement,
  current?: { count: number; neighborId?: string },
) {
  // When the last pair becomes a single view the entire strip disappears.
  // Move keyboard focus before React removes its owner.
  const list = trigger.closest('[role="tablist"]');
  if (list && trigger.matches(":focus-visible")) {
    const tabs = Array.from(list.querySelectorAll<HTMLElement>('[role="tab"]'));
    const index = tabs.findIndex((item) => {
      return item.dataset.tabId === id;
    });
    // A pending removal can leave a stale neighbor in the rendered strip.
    const next = current
      ? tabs.find((tab) => {
          return tab.dataset.tabId === current.neighborId;
        })
      : (tabs[index + 1] ?? tabs[index - 1]);
    const target =
      (current?.count ?? tabs.length) > 2 && next
        ? next
        : (list
            .closest("[data-main-tabs]")
            ?.querySelector<HTMLElement>("[data-new-tab]") ??
          list.closest<HTMLElement>('[data-sidebar-layout-owner="panel"]'));
    target?.focus({ preventScroll: true });
  }
}
