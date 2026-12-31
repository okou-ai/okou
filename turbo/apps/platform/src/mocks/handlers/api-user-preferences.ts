import {
  SUPPORTED_USER_LOCALES,
  type UserPreferences,
  userPreferencesContract,
} from "@okouai/api-contracts/contracts/user-preferences";
import { mockApi } from "../msw-contract.ts";

export function defaultPreferences(): UserPreferences {
  return {
    timezone: null,
    locale: null,
    supportedLocales: [...SUPPORTED_USER_LOCALES],
    sendMode: "enter",
    imagePreviewMode: "sidebar",
    cloudBrowserEnabledByDefault: true,
    forYouCoverId: null,
    threadRecentsCollapsed: true,
    threadRecentsExpandedRows: 3,
    theme: "system",
    colorTheme: null,
    presentationFormat: null,
    debugRunUntil: null,
    memoryInitialized: true,
  };
}

let mockPreferences = defaultPreferences();

export function resetMockUserPreferences(): void {
  mockPreferences = defaultPreferences();
}

export function setMockUserPreferences(
  overrides: Partial<UserPreferences>,
): void {
  mockPreferences = { ...mockPreferences, ...overrides };
}

export const apiUserPreferencesHandlers = [
  mockApi(userPreferencesContract.initialize, ({ body, respond }) => {
    mockPreferences = {
      ...mockPreferences,
      timezone: mockPreferences.timezone ?? body.timezone ?? null,
      locale: mockPreferences.locale ?? body.locale,
      memoryInitialized: true,
    };
    return respond(200, mockPreferences);
  }),
  mockApi(userPreferencesContract.get, ({ respond }) => {
    if (mockPreferences.timezone === null || mockPreferences.locale === null) {
      return respond(409, {
        error: {
          code: "USER_PREFERENCES_UNINITIALIZED",
          message: "User preferences require timezone or locale initialization",
        },
      });
    }
    return respond(200, mockPreferences);
  }),
  mockApi(userPreferencesContract.update, ({ body, respond }) => {
    const { shortcuts, ...rest } = body;
    Object.assign(mockPreferences, rest);
    if (shortcuts) {
      const next = { ...mockPreferences.shortcuts };
      if (Object.keys(shortcuts.overrides).length) {
        next[shortcuts.platform] = shortcuts.overrides;
      } else {
        delete next[shortcuts.platform];
      }
      mockPreferences.shortcuts = next;
    }
    return respond(200, mockPreferences);
  }),
];
