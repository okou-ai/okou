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

type WorkspacePreferences = ReturnType<typeof workspacePreferences>;

interface ConfirmedPreferences {
  readonly scope: symbol;
  readonly revision: number;
  readonly fields: Partial<WorkspacePreferences>;
}

interface PendingPreferenceSaves {
  readonly scope: symbol;
  readonly writes: readonly ReadonlySet<string>[];
  readonly reconcile: boolean;
}

// Keep the identity of the client without retaining credentials or outstanding reads.
const preferenceScope$ = computed((get) => {
  get(apiClient$);
  return Symbol();
});
const confirmedPreferences$ = state<ConfirmedPreferences | null>(null);
const pendingPreferenceSaves$ = state<PendingPreferenceSaves | null>(null);
const preferenceReadRevision$ = state(0);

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

const initialUserPreferences$ = computed(async (get) => {
  get(preferenceReadRevision$);
  const createClient = get(apiClient$);
  const client = createClient(userPreferencesContract);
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

export const userPreferences$ = computed(async (get) => {
  const confirmed = get(confirmedPreferences$);
  const scope = get(preferenceScope$);
  const revision = get(preferenceReadRevision$);
  const initial = await get(initialUserPreferences$);
  return confirmed?.scope === scope && confirmed.revision === revision
    ? { ...initial, ...confirmed.fields }
    : initial;
});

function confirmedFields(
  update: UpdateUserPreferencesRequest,
  result: UserPreferences,
): Partial<WorkspacePreferences> {
  const timezone = update.timezone === undefined ? undefined : result.timezone;
  const locale = update.locale === undefined ? undefined : result.locale;
  if (timezone === null || locale === null) {
    throw new Error("Preference write response omitted a written value");
  }
  if (
    update.presentationFormat !== undefined &&
    result.presentationFormat !== update.presentationFormat
  ) {
    throw new Error("Presentation format write was not confirmed");
  }
  if (update.debugRunDuration !== undefined && !result.debugRunUntil) {
    throw new Error("Debug logging deadline was not confirmed");
  }
  // Other fields in the response may come from a pre-write snapshot.
  return {
    ...(timezone !== undefined && { timezone }),
    ...(locale !== undefined && { locale }),
    ...(update.sendMode !== undefined && { sendMode: result.sendMode }),
    ...(update.cloudBrowserEnabledByDefault !== undefined && {
      cloudBrowserEnabledByDefault: result.cloudBrowserEnabledByDefault,
    }),
    ...(update.theme !== undefined && { theme: result.theme }),
    ...(update.colorTheme !== undefined && { colorTheme: result.colorTheme }),
    ...(update.presentationFormat !== undefined && {
      presentationFormat: result.presentationFormat,
    }),
    ...(update.forYouCoverId !== undefined && {
      forYouCoverId: result.forYouCoverId,
    }),
    ...(update.debugRunDuration !== undefined && {
      debugRunUntil: result.debugRunUntil,
    }),
  };
}

export const updateUserPreferenceWithOptions$ = command(
  async (
    { get, set },
    update: UpdateUserPreferencesRequest,
    options: { assertCurrent?: () => void; showErrorToast?: boolean },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const createClient = get(apiClient$);
    const initialRead = get(initialUserPreferences$);
    const scope = get(preferenceScope$);
    const revision = get(preferenceReadRevision$);
    const assertCurrent = options.assertCurrent;
    const client = createClient(userPreferencesContract, {
      getTokenGuard:
        assertCurrent &&
        (() => {
          assertCurrent();
          return assertCurrent;
        }),
    });
    const fields = Object.entries(update).flatMap(([key, value]) => {
      return value === undefined ? [] : [key];
    });
    const write = new Set(fields);
    const pending = get(pendingPreferenceSaves$);
    const scoped = pending?.scope === scope ? pending : null;
    const writes = scoped?.writes ?? [];
    set(pendingPreferenceSaves$, {
      scope,
      writes: [...writes, write],
      reconcile:
        Boolean(scoped?.reconcile) ||
        writes.some((other) => {
          return fields.some((field) => {
            return other.has(field);
          });
        }),
    });

    const save = (async () => {
      const saved = await accept(
        client.update({
          body: update,
          fetchOptions: { signal },
        }),
        [200],
        signal,
        { showErrorToast: options.showErrorToast },
      );
      signal.throwIfAborted();
      assertCurrent?.();
      const confirmed = confirmedFields(update, saved.body);
      if (
        get(apiClient$) === createClient &&
        get(initialUserPreferences$) === initialRead
      ) {
        const previous = get(confirmedPreferences$);
        set(confirmedPreferences$, {
          scope,
          revision,
          fields: {
            ...(previous?.scope === scope && previous.revision === revision
              ? previous.fields
              : {}),
            ...confirmed,
          },
        });
      }
    })();
    await save.finally(() => {
      const current = get(pendingPreferenceSaves$);
      if (current?.scope === scope) {
        const remaining = current.writes.filter((entry) => {
          return entry !== write;
        });
        const reconcile =
          current.reconcile || get(initialUserPreferences$) !== initialRead;
        if (remaining.length > 0) {
          set(pendingPreferenceSaves$, {
            ...current,
            writes: remaining,
            reconcile,
          });
        } else {
          set(pendingPreferenceSaves$, null);
          // A refreshed baseline or competing commits need one authoritative
          // read after all pending writes have finished.
          if (reconcile && get(apiClient$) === createClient) {
            set(confirmedPreferences$, null);
            set(preferenceReadRevision$, (version) => {
              return version + 1;
            });
          }
        }
      }
    });
  },
);

export const updateUserPreference$ = command(
  ({ set }, update: UpdateUserPreferencesRequest, signal: AbortSignal) => {
    return set(updateUserPreferenceWithOptions$, update, {}, signal);
  },
);
