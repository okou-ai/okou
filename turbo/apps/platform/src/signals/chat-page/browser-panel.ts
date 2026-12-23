import { command, computed, state } from "ccstate";
import { createBrowserSessionSignals } from "./browser-session-block.ts";
import { createChatEventSignals } from "./chat-event-signals.ts";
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
  const events = createChatEventSignals(id);
  const presence = createBrowserPresenceSignals(events);
  const onInput$ = command(({ get, set }) => {
    detach(
      set(presence.pageInput$, get(rootSignal$)),
      Reason.DomCallback,
      "take over the cloud browser from page input",
    );
  });
  return {
    events,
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
const readRun$ = command(async ({ get, set }, signal: AbortSignal) => {
  const events = get(runtime$)?.events;
  if (events) {
    await set(events.setup$, signal);
    signal.throwIfAborted();
    await set(events.catchUp$, signal);
  }
});
export const setupBrowserPanel$ = command(
  ({ get, set }, threadId: string, signal: AbortSignal) => {
    set(owner$, threadId);
    const viewer = get(browserPanel$);
    if (viewer) {
      set(viewer.subscribe$, signal);
      detach(set(readRun$, signal), Reason.Daemon);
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
