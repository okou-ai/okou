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
