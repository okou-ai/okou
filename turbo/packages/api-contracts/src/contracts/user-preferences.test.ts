import { describe, expect, it } from "vitest";

import {
  SUPPORTED_USER_LOCALES,
  updateUserPreferencesRequestSchema,
  type UserPreferences,
  userPreferencesSchema,
} from "./user-preferences";

describe("user preferences contract", () => {
  const basePreferences: UserPreferences = {
    timezone: null,
    locale: null,
    supportedLocales: ["en-US"],
    sendMode: "enter",
    cloudBrowserEnabledByDefault: true,
    forYouCoverId: null,
    threadRecentsCollapsed: true,
    threadRecentsExpandedRows: 3,
    presentationFormat: null,
    debugRunUntil: null,
    theme: null,
    colorTheme: null,
    memoryInitialized: true,
  };

  it("allows only whole, positive Recents heights within the indicator window", () => {
    for (const rows of [1, 6]) {
      const layout = {
        threadRecentsExpandedRows: rows,
        threadRecentsCollapsed: false,
      };
      expect(updateUserPreferencesRequestSchema.parse(layout)).toStrictEqual(
        layout,
      );
    }
    for (const rows of [0, 1.5, 7]) {
      expect(
        updateUserPreferencesRequestSchema.safeParse({
          threadRecentsExpandedRows: rows,
        }).success,
      ).toBe(false);
    }
  });

  it("accepts every current user locale in requests and API responses", () => {
    expect(SUPPORTED_USER_LOCALES).toStrictEqual([
      "en-US",
      "pt-BR",
      "ja-JP",
      "ko-KR",
      "id-ID",
      "de-DE",
      "es-ES",
      "it-IT",
      "fr-FR",
      "hi-IN",
      "zh-Hans",
      "zh-Hant",
    ]);

    expect(
      updateUserPreferencesRequestSchema.parse({ locale: "zh-Hant" }),
    ).toStrictEqual({ locale: "zh-Hant" });

    const preferences = userPreferencesSchema.parse({
      ...basePreferences,
      locale: "zh-Hant",
      supportedLocales: [...SUPPORTED_USER_LOCALES],
    });

    expect(preferences.locale).toBe("zh-Hant");
    expect(preferences.supportedLocales).toStrictEqual([
      ...SUPPORTED_USER_LOCALES,
    ]);
  });

  describe("presentation format", () => {
    it.each(["html", "pptx", null] as const)(
      "preserves the presentation format %s in responses",
      (presentationFormat) => {
        const response = { ...basePreferences, presentationFormat };

        expect(userPreferencesSchema.parse(response)).toStrictEqual(response);
      },
    );

    it.each(["html", "pptx"] as const)(
      "accepts %s as the only preference update",
      (presentationFormat) => {
        expect(
          updateUserPreferencesRequestSchema.parse({ presentationFormat }),
        ).toStrictEqual({ presentationFormat });
      },
    );

    it("keeps the format optional for existing preference updates", () => {
      expect(
        updateUserPreferencesRequestSchema.parse({ theme: "dark" }),
      ).toStrictEqual({ theme: "dark" });
    });

    it("does not allow clearing the format on update", () => {
      expect(
        updateUserPreferencesRequestSchema.safeParse({
          presentationFormat: null,
        }).success,
      ).toBe(false);
    });

    it("still requires at least one preference to update", () => {
      expect(updateUserPreferencesRequestSchema.safeParse({}).success).toBe(
        false,
      );
    });
  });
});
