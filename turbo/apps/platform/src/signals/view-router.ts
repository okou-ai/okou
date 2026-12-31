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
