import { describe, expect, it } from "vitest";

import {
  SUPPORTED_USER_LOCALES,
  updateUserPreferencesRequestSchema,
  userLocaleSchema,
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

  it("accepts older preferences but never saves fullscreen as the image preview mode", () => {
    expect(userPreferencesSchema.parse(basePreferences)).toStrictEqual(
      basePreferences,
    );
    expect(
      updateUserPreferencesRequestSchema.safeParse({
        imagePreviewMode: "fullscreen",
      }).success,
    ).toBe(false);
  });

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

  it("accepts Indonesian as a user locale", () => {
    const preferences = userPreferencesSchema.parse({
      ...basePreferences,
      locale: "id-ID",
      supportedLocales: ["en-US", "pt-BR", "id-ID"],
    });

    expect(preferences.locale).toBe("id-ID");
  });

  it("accepts the canonical Japanese locale", () => {
    expect(userLocaleSchema.parse("ja-JP")).toBe("ja-JP");
    expect(
      userPreferencesSchema.parse({
        ...basePreferences,
        locale: "ja-JP",
        supportedLocales: ["en-US", "pt-BR", "ja-JP"],
      }),
    ).toMatchObject({
      locale: "ja-JP",
      supportedLocales: ["en-US", "pt-BR", "ja-JP"],
    });
  });

  it("accepts the canonical Korean locale", () => {
    expect(userLocaleSchema.parse("ko-KR")).toBe("ko-KR");
    expect(
      userPreferencesSchema.parse({
        ...basePreferences,
        locale: "ko-KR",
        supportedLocales: ["en-US", "pt-BR", "ja-JP", "ko-KR"],
      }),
    ).toMatchObject({
      locale: "ko-KR",
      supportedLocales: ["en-US", "pt-BR", "ja-JP", "ko-KR"],
    });
  });

  it("accepts the canonical Spanish locale", () => {
    expect(userLocaleSchema.parse("es-ES")).toBe("es-ES");
    expect(
      userPreferencesSchema.parse({
        ...basePreferences,
        locale: "es-ES",
        supportedLocales: ["en-US", "pt-BR", "ja-JP", "es-ES"],
      }),
    ).toMatchObject({
      locale: "es-ES",
      supportedLocales: ["en-US", "pt-BR", "ja-JP", "es-ES"],
    });
  });

  it("accepts Italian in preference requests and supported locale responses", () => {
    expect(
      updateUserPreferencesRequestSchema.parse({ locale: "it-IT" }),
    ).toStrictEqual({ locale: "it-IT" });

    const preferences = userPreferencesSchema.parse({
      ...basePreferences,
      locale: "it-IT",
      supportedLocales: ["en-US", "it-IT"],
    });

    expect(preferences.locale).toBe("it-IT");
    expect(preferences.supportedLocales).toStrictEqual(["en-US", "it-IT"]);
  });

  it("accepts every current user locale in an API response", () => {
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

    it("does not allow clearing the format or writing an unsupported one", () => {
      expect(
        updateUserPreferencesRequestSchema.safeParse({
          presentationFormat: null,
        }).success,
      ).toBe(false);
      expect(
        updateUserPreferencesRequestSchema.safeParse({
          presentationFormat: "pdf",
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
