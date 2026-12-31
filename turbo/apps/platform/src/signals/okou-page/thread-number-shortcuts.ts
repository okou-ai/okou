import { numberedShortcutBinding } from "../../lib/global-keyboard-shortcuts.ts";
import { command, computed } from "ccstate";
import { matchShortcut } from "@okouai/ui";
import { keyboardShortcutHintsVisible$ } from "../keyboard-shortcut-hints.ts";
import { standaloneDisplayMode$ } from "./shortcut-display-mode.ts";

export const threadNumberShortcutGroup$ = computed(
  (): "safariThread" | "thread" => {
    // Safari's macOS web apps consume Command+1-9 before dispatching DOM events.
    // iPadOS can report a Macintosh user agent, but has multiple touch points.
    return /Macintosh.*Version\/[\d.]+.*Safari\//.test(navigator.userAgent) &&
      navigator.maxTouchPoints <= 1
      ? "safariThread"
      : "thread";
  },
);

export const threadNumberShortcutsEnabled$ = computed((get) => {
  return get(standaloneDisplayMode$);
});

export const threadNumberShortcutHintsVisible$ = computed((get) => {
  return (
    get(threadNumberShortcutsEnabled$) && get(keyboardShortcutHintsVisible$)
  );
});

export const threadNumberShortcutIndex$ = command(
  ({ get }, event: KeyboardEvent): number | undefined => {
    if (
      !get(threadNumberShortcutsEnabled$) ||
      event.defaultPrevented ||
      event.repeat ||
      event.isComposing ||
      event.keyCode === 229
    ) {
      return undefined;
    }
    const group = get(threadNumberShortcutGroup$);
    for (let index = 0; index < 9; index++) {
      if (
        matchShortcut(
          numberedShortcutBinding({ group, digit: index + 1 }),
          event,
        )
      ) {
        return index;
      }
    }
    return undefined;
  },
);
