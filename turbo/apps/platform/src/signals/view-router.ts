import { command, computed, state, type Computed } from "ccstate";
import { onRef, resetSignal } from "./utils.ts";

interface ViewSession {
  readonly key: string;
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
  const current$ = state<ViewSession | null>(null);
  const reset$ = resetSignal();
  const session$ = computed((get) => {
    return get(current$);
  });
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
      if (!reload && previous?.key === key && !previous.signal.aborted) {
        return { signal: previous.signal, changed: false };
      }
      const signal = set(reset$, parent);
      set(current$, { key, signal });
      return { signal, changed: true };
    },
  );
  return { ...route, session$, setup$, stop$ };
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
