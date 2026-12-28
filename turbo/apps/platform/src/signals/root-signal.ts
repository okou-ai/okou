import { command, computed, state } from "ccstate";
import { setPageSignal$ } from "./page-signal.ts";

const innerRootSignal$ = state<AbortSignal | undefined>(undefined);
const innerRootVersion$ = state(0);

/** A signal-free invalidation key for values scoped to one app root. */
export const rootVersion$ = computed((get) => {
  return get(innerRootVersion$);
});

// eslint-disable-next-line ccstate/no-computed-signal -- migrate this computed away from AbortSignal ownership
export const rootSignal$ = computed((get) => {
  // eslint-disable-next-line ccstate/no-get-signal
  const signal = get(innerRootSignal$);
  if (!signal) {
    throw new Error("No root signal");
  }
  return signal;
});

export const setRootSignal$ = command(({ set }, signal: AbortSignal) => {
  set(innerRootSignal$, signal);
  // Public callbacks can render before the first route installs its lifetime.
  set(setPageSignal$, signal);
  set(innerRootVersion$, (version) => {
    return version + 1;
  });
});
