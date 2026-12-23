import { command, computed, state } from "ccstate";
import { createBrowserSessionSignals } from "./browser-session-block.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-pane-state.ts";
import { detach, Reason } from "../utils.ts";
import { rootSignal$ } from "../root-signal.ts";

const viewerRequested$ = computed(() => {
  return true;
});
const owner$ = state<string | null>(null);
const onInput$ = command(({ get, set }) => {
  const id = get(owner$);
  const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
    (candidate) => {
      return candidate?.threadId === id;
    },
  );
  if (thread) {
    detach(
      set(thread.browserPresence.pageInput$, get(rootSignal$)),
      Reason.DomCallback,
      "take over the cloud browser from page input",
    );
  }
});
export const browserPanel$ = computed((get) => {
  const id = get(owner$);
  return id
    ? createBrowserSessionSignals(id, viewerRequested$, onInput$)
    : null;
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
