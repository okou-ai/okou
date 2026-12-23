import { command, computed, state } from "ccstate";
import { createBrowserSessionSignals } from "./browser-session-block.ts";
import { createBrowserPresenceSignals } from "./browser-presence.ts";
import { detach, Reason } from "../utils.ts";

const viewerRequested$ = computed(() => {
  return true;
});
const runtime$ = state<ReturnType<typeof createBrowserPanel> | null>(null);
function createBrowserPanel(id: string, signal: AbortSignal) {
  const presence = createBrowserPresenceSignals(id);
  const onInput$ = command(({ set }) => {
    detach(
      set(presence.pageInput$, signal),
      Reason.DomCallback,
      "take over the cloud browser from page input",
    );
  });
  return {
    presence,
    viewer: createBrowserSessionSignals(id, viewerRequested$, onInput$, signal),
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
    set(runtime$, createBrowserPanel(threadId, signal));
    const viewer = get(browserPanel$);
    if (viewer) {
      set(viewer.subscribe$, signal);
    }
    signal.addEventListener(
      "abort",
      () => {
        set(runtime$, null);
      },
      { once: true },
    );
  },
);
