import { localStorageSignals } from "./external/local-storage.ts";
import { playTreeIntro } from "../lib/christmas-intro.ts";
import { command, computed, state } from "ccstate";
import { timeout } from "signal-timers";
import { now } from "../lib/time.ts";
import { activeRoute$ } from "./active-route.ts";
import { onRef, resetSignal, waitForAnimationFrame } from "./utils.ts";

const start = Date.parse("2026-12-19T00:00:00-08:00");
const end = Date.parse("2027-01-11T00:00:00-08:00");
const active$ = state(false);

// The tree page is owned by the App. Until it is configured the entry is off.
function treePath(): string | null {
  const path: unknown = import.meta.env.VITE_CHRISTMAS_TREE_PATH;
  if (path !== "/holiday/tree") {
    return null;
  }
  return path;
}

export const christmasTreeHref$ = computed((get) => {
  if (!get(active$)) {
    return null;
  }
  const route = get(activeRoute$);
  return route === "home" || route === "chat" ? treePath() : null;
});

export const mountChristmasEntry$ = onRef(
  command(({ set }, element: HTMLElement, signal: AbortSignal) => {
    if (!treePath()) {
      return;
    }
    function refresh() {
      const time = now();
      set(active$, time >= start && time < end);
      return time;
    }
    // Schedule only the next boundary, including for a tab opened before launch.
    function schedule() {
      const time = refresh();
      if (time < end) {
        const remaining = (time < start ? start : end) - time;
        timeout(schedule, Math.min(remaining, 2_147_483_647), { signal });
      }
    }
    schedule();
    element.ownerDocument.addEventListener("visibilitychange", refresh, {
      signal,
    });
    window.addEventListener("pageshow", refresh, { signal });
  }),
);

const intro = localStorageSignals("christmas_2026_intro");
const resetIntro$ = resetSignal();
export const showChristmasIntro$ = onRef(
  command(async ({ set }, link: HTMLElement, signal: AbortSignal) => {
    if (now() < start || now() >= end) {
      return;
    }
    await waitForAnimationFrame(signal);
    signal.throwIfAborted();
    if (set(intro.readFresh$)) {
      return;
    }
    set(intro.set$, "seen");
    playTreeIntro(link, set(resetIntro$, signal), () => {
      set(resetIntro$, signal);
    });
  }),
);
