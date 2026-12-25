import { command, computed, state } from "ccstate";
import { setupAttachmentPage$ } from "./attachment-lifetime.ts";

const innerPageSignal$ = state<AbortSignal | undefined>(undefined);
export const setPageSignal$ = command(({ set }, signal: AbortSignal) => {
  set(innerPageSignal$, signal);
  set(setupAttachmentPage$, signal);
});

// eslint-disable-next-line ccstate/no-computed-signal -- migrate this computed away from AbortSignal ownership
export const pageSignal$ = computed((get) => {
  // eslint-disable-next-line ccstate/no-get-signal
  const signal = get(innerPageSignal$);
  if (!signal) {
    throw new Error("No page signal");
  }
  return signal;
});
