import {
  enum as zEnum,
  object,
  partialRecord,
  string,
  type infer as zInfer,
} from "zod";

// Stable IDs, shared by installed clients and the preferences write boundary.
export const installedShortcutDefaults = {
  searchSidebar: "mod+k",
  searchWorkspace: "mod+shift+f",
  toggleChatList: "mod+b",
  toggleWorkspacePanel: "mod+shift+b",
  togglePanelFullscreen: "mod+alt+e",
  switchToPreviousTab: "mod+shift+[",
  switchToNextTab: "mod+shift+]",
  switchToPreviousPanel: "mod+alt+[",
  switchToNextPanel: "mod+alt+]",
  closePanelTab: "mod+shift+w",
  showShortcuts: "shift+/",
  newChat: "mod+n",
  copyLink: "mod+l",
  rename: "f2",
  toggleChatPin: "mod+shift+d",
  toggleUnreadOnly: "mod+shift+u",
  toggleArchive: "mod+shift+x",
  newProject: "mod+shift+n",
  collapseProject: "mod+shift+arrowleft",
  expandProject: "mod+shift+arrowright",
  moveChatPinUp: "alt+shift+arrowup",
  moveChatPinDown: "alt+shift+arrowdown",
} as const;
export type ShortcutAction = keyof typeof installedShortcutDefaults;
export function isShortcutAction(key: string): key is ShortcutAction {
  return Object.hasOwn(installedShortcutDefaults, key);
}
export const shortcutActions = Object.keys(installedShortcutDefaults).filter(
  isShortcutAction,
);
const platformSchema = zEnum(["mac", "windows", "linux"]);
export type ShortcutPlatform = zInfer<typeof platformSchema>;

// Canonical order also makes equivalent chords compare equal. Bare text
// keys are never accepted as global bindings.
export const bindingSchema = string()
  .max(48)
  .regex(
    /^(?:(?:mod\+(?:ctrl\+)?(?:alt\+)?|ctrl\+(?:alt\+)?|alt\+)(?:shift\+)?(?:[a-z0-9/]|\[|\]|arrow(?:up|down|left|right)|f(?:[1-9]|1[0-9]|2[0-4]))|shift\+\/|f(?:[1-9]|1[0-9]|2[0-4]))$/u,
  );

const overridesSchema = partialRecord(
  // Older installed clients can still send their saved pin binding.
  zEnum([...shortcutActions, "togglePanelPin"] as const),
  bindingSchema.nullable(),
);
export type ShortcutOverrides = zInfer<typeof overridesSchema>;
export const shortcutPreferencesSchema = partialRecord(
  platformSchema,
  overridesSchema,
);
export type ShortcutPreferences = zInfer<typeof shortcutPreferencesSchema>;

export function shortcutConflict(
  action: ShortcutAction,
  binding: string,
  overrides: ShortcutOverrides,
) {
  if (!binding) {
    return;
  }
  return shortcutActions.find((other) => {
    const current =
      overrides[other] === undefined
        ? installedShortcutDefaults[other]
        : overrides[other];
    return other !== action && current === binding;
  });
}

// Installed clients could free a panel shortcut and assign its bracket to
// another action. Keep those profiles editable and give explicit bindings priority.
export function currentShortcutOverrides(overrides: ShortcutOverrides) {
  const { togglePanelPin: _retired, ...current } = overrides;
  for (const [panel, tab] of [
    ["switchToPreviousPanel", "switchToPreviousTab"],
    ["switchToNextPanel", "switchToNextTab"],
  ] as const) {
    const binding = installedShortcutDefaults[tab];
    if (
      current[panel] !== undefined &&
      current[panel] !== binding &&
      current[tab] === undefined &&
      shortcutConflict(tab, binding, current)
    ) {
      current[tab] = null;
    }
  }
  // These keys were previously available for other actions. Never let a new
  // default shadow a saved shortcut, or undo an explicit removal.
  for (const action of [
    "togglePanelFullscreen",
    "switchToPreviousPanel",
    "switchToNextPanel",
    "closePanelTab",
  ] as const) {
    const binding = installedShortcutDefaults[action];
    if (current[action] === binding) {
      delete current[action];
    } else if (
      current[action] === undefined &&
      shortcutConflict(action, binding, current)
    ) {
      current[action] = null;
    }
  }
  return current;
}

// These actions share the global dispatcher but never enter saved overrides.
export const fixedShortcuts = {
  scrollTop: "mod+arrowup",
  scrollBottom: "mod+arrowdown",
  previousThread: "mod+shift+arrowup",
  nextThread: "mod+shift+arrowdown",
  voiceInput: "mod+shift+e",
  changeIcon: "shift+f2",
} as const;

const fixedBindings = new Set<string>(Object.values(fixedShortcuts));

export function reservedShortcut(platform: ShortcutPlatform, binding: string) {
  return (
    fixedBindings.has(binding) ||
    [
      "mod+w",
      "mod+q",
      "mod+r",
      "mod+x",
      "mod+c",
      "mod+v",
      "mod+a",
      "mod+z",
      "mod+shift+z",
      "mod+shift+v",
    ].includes(binding) ||
    /^(?:mod|alt)\+[0-9]$/u.test(binding) ||
    (platform === "mac"
      ? /^ctrl\+shift\+[0-9]$/u
      : /^mod\+shift\+[0-9]$/u
    ).test(binding)
  );
}

export const shortcutUpdateSchema = object({
  platform: platformSchema,
  overrides: overridesSchema,
}).refine(({ platform, overrides }) => {
  const current = currentShortcutOverrides(overrides);
  return shortcutActions.every((action) => {
    const binding = overrides[action];
    return (
      binding === null ||
      binding === undefined ||
      (binding !== installedShortcutDefaults[action] &&
        (platform === "mac" || !binding.includes("ctrl+")) &&
        !reservedShortcut(platform, binding) &&
        !shortcutConflict(action, binding, current))
    );
  });
});
