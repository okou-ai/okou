import { command, computed, state } from "ccstate";
import { createBrowserSessionSignals } from "./browser-session-block.ts";
import { createBrowserPresenceSignals } from "./browser-presence.ts";
import { detach, Reason } from "../utils.ts";
import { rootSignal$ } from "../root-signal.ts";

const viewerRequested$ = computed(() => {
  return true;
});
const owner$ = state<string | null>(null);
const runtime$ = computed((get) => {
  const id = get(owner$);
  if (!id) {
    return null;
  }
  return createBrowserPanel(id);
});
function createBrowserPanel(id: string) {
  const presence = createBrowserPresenceSignals(id);
  const onInput$ = command(({ get, set }) => {
    detach(
      set(presence.pageInput$, get(rootSignal$)),
      Reason.DomCallback,
      "take over the cloud browser from page input",
    );
  });
  return {
    presence,
    viewer: createBrowserSessionSignals(id, viewerRequested$, onInput$),
  };
}
export const browserPanel$ = computed((get) => {
  return get(runtime$)?.viewer ?? null;
});
export const browserPresence$ = computed((get) => {
  return get(runtime$)?.presence;
});
export const setupBrowserPanel$ = command(
  ({ get, set }, threadId: string, signal: AbortSignal) => {
    set(owner$, threadId);
    const viewer = get(browserPanel$);
    if (viewer) {
      set(viewer.subscribe$, signal);
    }
    signal.addEventListener(
      "abort",
      () => {
        set(owner$, null);
      },
      { once: true },
    );
  },
);
