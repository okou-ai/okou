import {
  editableShortcutPlatform,
  resolveShortcuts,
} from "../../../lib/global-keyboard-shortcuts.ts";
import {
  shortcutActions,
  type ShortcutOverrides,
} from "@okouai/api-contracts/validators/keyboard-shortcuts";
import { command, computed, state } from "ccstate";
import { DEFAULT_USER_TIMEZONE, isValidTimeZone } from "@okouai/core/timezone";
import { userPreferencesContract } from "@okouai/api-contracts/client/user-preferences";
import type {
  UpdateUserPreferencesRequest,
  UserPreferences,
} from "@okouai/api-contracts/contracts/user-preferences";
import { authenticatedSessionGuard$, clerk$ } from "../../auth.ts";
import { apiClient$ } from "../../api-client.ts";
import { resolveInitialLocaleFallbackFromBrowser } from "../../../i18n/locale-fallback.ts";
import { isSupportedLocale } from "../../../i18n/resources.ts";
import { accept } from "../../../lib/accept.ts";

const preferenceReload$ = state(0);

// Keyboard events need a synchronous snapshot to decide whether to preventDefault.
// Install it before the first render and replace it only after a confirmed write.
const activeOverrides$ = state<ShortcutOverrides>({});
function localShortcuts(preferences: UserPreferences) {
  const platform = editableShortcutPlatform();
  return platform ? (preferences.shortcuts?.[platform] ?? {}) : {};
}
export const shortcutOverrides$ = computed((get) => {
  return get(activeOverrides$);
});
export const shortcuts$ = computed((get) => {
  return resolveShortcuts(get(activeOverrides$));
});

function initialTimezone(): string {
  // eslint-disable-next-line no-restricted-syntax -- 20261202: locale-formatters imports this module, so its browser zone would be an import cycle.
  const timezone = new Intl.DateTimeFormat().resolvedOptions().timeZone;
  return timezone && isValidTimeZone(timezone)
    ? timezone
    : DEFAULT_USER_TIMEZONE;
}

function initialLocale() {
  // initLocale$ has already loaded the initial locale before authenticated
  // bootstrap initializes the workspace preference.
  const locale = document.documentElement.lang;
  return isSupportedLocale(locale)
    ? locale
    : resolveInitialLocaleFallbackFromBrowser();
}

function workspacePreferences(preferences: UserPreferences) {
  const { timezone, locale } = preferences;
  if (timezone === null || !isValidTimeZone(timezone) || locale === null) {
    throw new Error("Preferences returned an uninitialized state");
  }
  return { ...preferences, timezone, locale };
}

const readPreferences$ = computed(async (get) => {
  get(preferenceReload$);
  const client = get(apiClient$)(userPreferencesContract);
  const result = await accept(client.get(), [200, 409]);
  return result.status === 200 && result.body.memoryInitialized
    ? workspacePreferences(result.body)
    : null;
});

// A first visit can use the initialization response without another GET.
const initialized$ = state<ReturnType<typeof workspacePreferences> | null>(
  null,
);

export const initializeUserPreferences$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (!clerk.user || !clerk.organization) {
      return;
    }
    const preferences = await get(readPreferences$);
    signal.throwIfAborted();
    if (preferences) {
      set(activeOverrides$, localShortcuts(preferences));
      return;
    }
    const client = get(apiClient$)(userPreferencesContract);
    const initialized = await accept(
      client.initialize({
        body: { timezone: initialTimezone(), locale: initialLocale() },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    set(activeOverrides$, localShortcuts(initialized.body));
    set(initialized$, workspacePreferences(initialized.body));
  },
);

export const userPreferences$ = computed(async (get) => {
  const preferences = get(initialized$) ?? (await get(readPreferences$));
  if (!preferences) {
    throw new Error("Workspace preferences have not been initialized");
  }
  return preferences;
});

export const updateUserPreference$ = command(
  async (
    { get, set },
    update: UpdateUserPreferencesRequest,
    signal: AbortSignal,
  ) => {
    const format = update.presentationFormat;
    const guardSession =
      update.shortcuts !== undefined ||
      format !== undefined ||
      update.threadRecentsCollapsed !== undefined ||
      update.threadRecentsExpandedRows !== undefined;
    const assertCurrent = guardSession
      ? await get(authenticatedSessionGuard$)
      : undefined;
    signal.throwIfAborted();
    assertCurrent?.();
    const client = get(apiClient$)(userPreferencesContract, {
      getTokenGuard:
        assertCurrent &&
        (() => {
          assertCurrent();
          return assertCurrent;
        }),
    });
    const saved = await accept(
      client.update({ body: update, fetchOptions: { signal } }),
      [200],
      signal,
      { showErrorToast: format === undefined },
    );
    signal.throwIfAborted();
    assertCurrent?.();
    if (format !== undefined && saved.body.presentationFormat !== format) {
      throw new Error("Presentation format write was not confirmed");
    }
    if (update.debugRunDuration !== undefined && !saved.body.debugRunUntil) {
      throw new Error("Debug logging deadline was not confirmed");
    }
    if (update.shortcuts) {
      const confirmed = localShortcuts(saved.body);
      const expected = update.shortcuts.overrides;
      if (
        !saved.body.shortcuts ||
        shortcutActions.some((action) => {
          return confirmed[action] !== expected[action];
        })
      ) {
        throw new Error("Shortcut update was not confirmed");
      }
      set(activeOverrides$, confirmed);
    }
    set(initialized$, null);
    set(preferenceReload$, (value) => {
      return value + 1;
    });
  },
);
