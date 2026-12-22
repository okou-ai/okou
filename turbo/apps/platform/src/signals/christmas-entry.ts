import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { ROUTES } from "./route-paths.ts";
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

export const christmasEnabled$ = computed(async (get) => {
  const features = await get(featureSwitches$);
  return features[FeatureSwitchKey.Christmas2026];
});

export const christmasTreeHref$ = computed(async (get) => {
  if (!get(active$)) {
    return null;
  }
  const route = get(activeRoute$);
  if (route !== "home" && route !== "chat") {
    return null;
  }
  return (await get(christmasEnabled$)) ? ROUTES.christmas : null;
});

export const mountChristmasEntry$ = onRef(
  command(({ set }, element: HTMLElement, signal: AbortSignal) => {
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
