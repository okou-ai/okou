import { authenticatedSessionKey$ } from "../../auth.ts";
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
import { clearSettingLanding$ } from "./settings-search.ts";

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
  // Filtering rows in and out must not land on one of them again.
  set(clearSettingLanding$);
});
export const resetShortcutEditor$ = command(({ set }) => {
  set(editor$, initial);
});

type ShortcutChange =
  { action: ShortcutAction; binding: string | null } | "reset";

const write$ = state<{
  session: string | null;
  platform: string;
  result: Promise<void>;
} | null>(null);

export const shortcutSave$ = computed((get) => {
  const write = get(write$);
  return write &&
    write.session === get(authenticatedSessionKey$) &&
    write.platform === get(editableShortcutPlatform$)
    ? write.result
    : undefined;
});

const applyShortcut$ = command(
  async ({ get, set }, change: ShortcutChange, signal: AbortSignal) => {
    const platform = get(editableShortcutPlatform$);
    if (!platform) {
      return;
    }
    const dialog = get(editor$).dialog;
    const session = get(authenticatedSessionKey$);
    // Each update replaces a whole profile. Serialize edits even when the
    // keyboard settings section unmounts and a fresh view takes its place.
    const previous = get(shortcutSave$);
    if (previous) {
      await previous;
      signal.throwIfAborted();
      if (
        session !== get(authenticatedSessionKey$) ||
        platform !== get(editableShortcutPlatform$)
      ) {
        return;
      }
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

export const saveShortcut$ = command(
  async ({ get, set }, change: ShortcutChange, signal: AbortSignal) => {
    const platform = get(editableShortcutPlatform$);
    if (!platform) {
      return;
    }
    const session = get(authenticatedSessionKey$);
    const result = set(applyShortcut$, change, signal);
    set(write$, { session, platform, result });
    await result.finally(() => {
      if (get(write$)?.result === result) {
        set(write$, null);
      }
    });
  },
);
