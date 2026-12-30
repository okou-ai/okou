import {
  installedShortcutDefaults,
  shortcutActions,
  type ShortcutAction,
  type ShortcutOverrides,
  type ShortcutPlatform,
} from "@okouai/api-contracts/validators/keyboard-shortcuts";
import { isStandalonePwa } from "./keyboard-dismiss-gesture.ts";

export function isInstalledApp() {
  return window.okouDesktop !== undefined || isStandalonePwa();
}

export function shortcutPlatform(): ShortcutPlatform | null {
  const agent = navigator.userAgent;
  if (/Android|iPhone|iPad|iPod|CrOS/u.test(agent)) {
    return null;
  }
  if (/Macintosh|Mac OS X/u.test(agent)) {
    return navigator.maxTouchPoints > 1 ? null : "mac";
  }
  if (/Windows/u.test(agent)) {
    return "windows";
  }
  return /Linux/u.test(agent) ? "linux" : null;
}

export function editableShortcutPlatform() {
  return isInstalledApp() ? shortcutPlatform() : null;
}

export interface ShortcutHint {
  readonly binding: string;
  readonly ariaKeyShortcuts: string | undefined;
}

export type Shortcuts = Record<ShortcutAction, ShortcutHint>;

function ariaShortcut(binding: string) {
  if (!binding) {
    return undefined;
  }
  const keys = binding
    .split("+")
    .map((key) => {
      switch (key) {
        case "mod": {
          return "Meta";
        }
        case "ctrl": {
          return "Control";
        }
        case "shift": {
          return "Shift";
        }
        case "alt": {
          return "Alt";
        }
        case "arrowup": {
          return "ArrowUp";
        }
        case "arrowdown": {
          return "ArrowDown";
        }
        case "arrowleft": {
          return "ArrowLeft";
        }
        case "arrowright": {
          return "ArrowRight";
        }
        case "/": {
          return binding.includes("shift+") ? "?" : "/";
        }
        default: {
          return key.toUpperCase();
        }
      }
    })
    .join("+");
  return binding.startsWith("mod+") && !binding.includes("ctrl+")
    ? keys + " " + keys.replace("Meta", "Control")
    : keys;
}

export function defaultShortcut(action: ShortcutAction) {
  if (!isInstalledApp()) {
    if (action === "newChat") {
      return "mod+shift+o";
    }
    if (action === "newProject" || action === "copyLink") {
      return "";
    }
  }
  return installedShortcutDefaults[action];
}

export function resolveShortcuts(overrides: ShortcutOverrides): Shortcuts {
  return Object.fromEntries(
    shortcutActions.map((action) => {
      const override = overrides[action];
      const binding =
        override === undefined ? defaultShortcut(action) : (override ?? "");
      return [action, { binding, ariaKeyShortcuts: ariaShortcut(binding) }];
    }),
  ) as Shortcuts;
}

const systemNames = {
  mac: "macOS",
  windows: "Windows",
  linux: "Linux",
} as const;

export function shortcutSystemName() {
  const platform = editableShortcutPlatform();
  return platform ? systemNames[platform] : null;
}

// Keep recording consistent with matchShortcut, including shifted punctuation
// and Option keys that produce symbols on macOS.
export function recordShortcut(
  event: KeyboardEvent,
  platform: ShortcutPlatform,
) {
  const mac = platform === "mac";
  if (!mac && event.metaKey) {
    return "";
  }
  let key = event.key.toLowerCase();
  if (key === "?") {
    key = "/";
  } else if (
    event.altKey &&
    !/^[a-z]$/u.test(key) &&
    /^Key[A-Z]$/u.test(event.code)
  ) {
    key = event.code.slice(3).toLowerCase();
  } else if (
    (event.altKey || event.shiftKey) &&
    /^Digit[0-9]$/u.test(event.code)
  ) {
    key = event.code.slice(5);
  }
  return [
    (mac ? event.metaKey : event.ctrlKey) && "mod",
    mac && event.ctrlKey && "ctrl",
    event.altKey && "alt",
    event.shiftKey && "shift",
    key,
  ]
    .filter(Boolean)
    .join("+");
}
