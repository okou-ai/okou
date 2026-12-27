import { command, computed, state } from "ccstate";
import { DEFAULT_USER_TIMEZONE, isValidTimeZone } from "@okouai/core/timezone";
import { userPreferencesContract } from "@okouai/api-contracts/client/user-preferences";
import type {
  UpdateUserPreferencesRequest,
  UserPreferences,
} from "@okouai/api-contracts/contracts/user-preferences";
import { apiClient$ } from "../../api-client.ts";
import { resolveInitialLocaleFallbackFromBrowser } from "../../../i18n/locale-fallback.ts";
import { isSupportedLocale } from "../../../i18n/resources.ts";
import { accept } from "../../../lib/accept.ts";

const preferenceReload$ = state(0);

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
  return {
    timezone,
    locale,
    supportedLocales: preferences.supportedLocales,
    sendMode: preferences.sendMode,
    cloudBrowserEnabledByDefault: preferences.cloudBrowserEnabledByDefault,
    theme: preferences.theme,
    colorTheme: preferences.colorTheme,
    presentationFormat: preferences.presentationFormat,
    forYouCoverId: preferences.forYouCoverId,
    debugRunUntil: preferences.debugRunUntil,
  };
}

export const userPreferences$ = computed(async (get) => {
  get(preferenceReload$);
  const client = get(apiClient$)(userPreferencesContract);
  const result = await accept(client.get(), [200, 409]);
  if (result.status === 200 && result.body.memoryInitialized) {
    return workspacePreferences(result.body);
  }
  const initialized = await accept(
    client.initialize({
      body: { timezone: initialTimezone(), locale: initialLocale() },
    }),
    [200],
  );
  return workspacePreferences(initialized.body);
});

export const updateUserPreferenceWithOptions$ = command(
  async (
    { get, set },
    update: UpdateUserPreferencesRequest,
    options: { assertCurrent?: () => void; showErrorToast?: boolean },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const assertCurrent = options.assertCurrent;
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
      { showErrorToast: options.showErrorToast },
    );
    signal.throwIfAborted();
    assertCurrent?.();
    if (
      update.presentationFormat !== undefined &&
      saved.body.presentationFormat !== update.presentationFormat
    ) {
      throw new Error("Presentation format write was not confirmed");
    }
    if (update.debugRunDuration !== undefined && !saved.body.debugRunUntil) {
      throw new Error("Debug logging deadline was not confirmed");
    }
    set(preferenceReload$, (value) => {
      return value + 1;
    });
  },
);

export const updateUserPreference$ = command(
  ({ set }, update: UpdateUserPreferencesRequest, signal: AbortSignal) => {
    return set(updateUserPreferenceWithOptions$, update, {}, signal);
  },
);
