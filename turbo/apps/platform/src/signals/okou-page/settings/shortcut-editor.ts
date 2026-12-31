import { command, computed, state } from "ccstate";
import {
  installedShortcutDefaults,
  shortcutUpdateSchema,
  type ShortcutAction,
  type ShortcutOverrides,
} from "@okouai/api-contracts/validators/keyboard-shortcuts";
import {
  editableShortcutPlatform$,
  shortcutOverrides$,
  updateUserPreference$,
} from "./user-preferences.ts";

type ShortcutEdit = {
  readonly action: ShortcutAction;
  readonly draft?: string;
};
interface Editor {
  readonly query: string;
  readonly modified: boolean;
  readonly dialog: ShortcutEdit | "reset" | null;
}

const initial = { query: "", modified: false, dialog: null } as const;
const editor$ = state<Editor>(initial);
export const shortcutEditor$ = computed((get) => {
  const editor = get(editor$);
  return get(editableShortcutPlatform$)
    ? editor
    : { ...initial, query: editor.query };
});
export const editShortcuts$ = command(({ set }, change: Partial<Editor>) => {
  set(editor$, (previous) => {
    return { ...previous, ...change };
  });
});
export const resetShortcutEditor$ = command(({ set }) => {
  set(editor$, initial);
});

export const saveShortcut$ = command(
  async (
    { get, set },
    change: { action: ShortcutAction; binding: string | null } | "reset",
    signal: AbortSignal,
  ) => {
    const platform = get(editableShortcutPlatform$);
    if (!platform) {
      return;
    }
    const overrides: ShortcutOverrides = {};
    if (change !== "reset") {
      Object.assign(overrides, get(shortcutOverrides$));
      if ((change.binding ?? "") === installedShortcutDefaults[change.action]) {
        delete overrides[change.action];
      } else {
        overrides[change.action] = change.binding;
      }
    }
    const shortcuts = shortcutUpdateSchema.parse({ platform, overrides });
    const dialog = get(editor$).dialog;
    await set(updateUserPreference$, { shortcuts }, signal);
    signal.throwIfAborted();
    if (get(editor$).dialog === dialog) {
      set(editShortcuts$, {
        dialog: null,
        ...(Object.keys(overrides).length === 0 ? { modified: false } : {}),
      });
    }
  },
);
