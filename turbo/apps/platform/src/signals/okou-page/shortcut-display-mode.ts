import { command, computed, state } from "ccstate";
import { hideKeyboardShortcutHints$ } from "../keyboard-shortcut-hints.ts";
import { onDomEventFn } from "../utils.ts";

const standalone$ = state(false);

export const standaloneDisplayMode$ = computed((get) => {
  return get(standalone$);
});

export const installedApp$ = computed((get) => {
  return window.okouDesktop !== undefined || get(standaloneDisplayMode$);
});

export const setupShortcutDisplayMode$ = command(
  ({ set }, signal: AbortSignal) => {
    const displayModes = [
      window.matchMedia("(display-mode: standalone)"),
      window.matchMedia("(display-mode: window-controls-overlay)"),
    ];
    const updateDisplayMode = onDomEventFn(() => {
      set(
        standalone$,
        displayModes.some((mode) => {
          return mode.matches;
        }),
      );
      set(hideKeyboardShortcutHints$);
    });
    updateDisplayMode(undefined);
    for (const mode of displayModes) {
      mode.addEventListener("change", updateDisplayMode, { signal });
    }
  },
);
