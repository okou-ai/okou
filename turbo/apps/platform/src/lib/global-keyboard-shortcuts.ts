import {
  installedShortcutDefaults,
  shortcutActions,
  type ShortcutAction,
  type ShortcutOverrides,
  type ShortcutPlatform,
} from "@okouai/api-contracts/validators/keyboard-shortcuts";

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

export interface ShortcutHint {
  readonly binding: string;
  readonly ariaKeyShortcuts: string | undefined;
}

export type Shortcuts = Record<ShortcutAction, ShortcutHint>;

export const previousSidebarShortcut = "mod+shift+arrowup";
export const nextSidebarShortcut = "mod+shift+arrowdown";

export function sidebarSectionShortcuts(index: number) {
  const digit = index + 1;
  // Browser tabs and standalone PWA chat rows already own Mod+number.
  const desktop = window.okouDesktop ? `mod+${digit}` : "";
  const modifier = shortcutPlatform() === "mac" ? "Meta" : "Control";
  return {
    alt: `alt+${digit}`,
    desktop,
    ariaKeyShortcuts: desktop
      ? `${modifier}+${digit} Alt+${digit}`
      : `Alt+${digit}`,
  };
}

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

function defaultShortcut(action: ShortcutAction, installed: boolean) {
  if (!installed) {
    if (action === "newChat") {
      return "mod+shift+o";
    }
    if (action === "newProject" || action === "copyLink") {
      return "";
    }
  }
  return installedShortcutDefaults[action];
}

export function resolveShortcuts(
  overrides: ShortcutOverrides,
  installed: boolean,
): Shortcuts {
  return Object.fromEntries(
    shortcutActions.map((action) => {
      const override = overrides[action];
      const binding =
        override === undefined
          ? defaultShortcut(action, installed)
          : (override ?? "");
      return [action, { binding, ariaKeyShortcuts: ariaShortcut(binding) }];
    }),
  ) as Shortcuts;
}

const systemNames = {
  mac: "macOS",
  windows: "Windows",
  linux: "Linux",
} as const;

export function shortcutSystemName(platform: ShortcutPlatform | null) {
  return platform ? systemNames[platform] : null;
}

const shiftedPunctuation: Readonly<Record<string, string>> = {
  "?": "/",
  "{": "[",
  "}": "]",
};

// Keep recording consistent with matchShortcut, including shifted punctuation
// and Option keys that produce symbols on macOS.
export function recordShortcut(
  event: KeyboardEvent,
  platform: ShortcutPlatform,
) {
  const mac = platform === "mac";
  if (
    !mac &&
    (event.metaKey || (event.ctrlKey && event.getModifierState("AltGraph")))
  ) {
    return "";
  }
  let key = event.key.toLowerCase();
  if (event.shiftKey && Object.hasOwn(shiftedPunctuation, key)) {
    key = shiftedPunctuation[key];
  } else if (
    mac &&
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
