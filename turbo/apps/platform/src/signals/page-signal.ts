import { command, computed, state } from "ccstate";
import { setupAttachmentPage$ } from "./attachment-lifetime.ts";
import { rootSignal$ } from "./root-signal.ts";

const innerPageSignal$ = state<AbortSignal | undefined>(undefined);
export const setPageSignal$ = command(({ set }, signal: AbortSignal) => {
  set(innerPageSignal$, signal);
  set(setupAttachmentPage$, signal);
});

// eslint-disable-next-line ccstate/no-computed-signal -- migrate this computed away from AbortSignal ownership
export const pageSignal$ = computed((get) => {
  // Public callbacks can render before the first route installs its lifetime.
  // eslint-disable-next-line ccstate/no-get-signal
  return get(innerPageSignal$) ?? get(rootSignal$);
});
