import { describe, expect, it } from "vitest";

import {
  SUPPORTED_USER_LOCALES,
  type UserPreferencesResponse,
  updateUserPreferencesRequestSchema,
  userLocaleSchema,
  userPreferencesResponseSchema,
} from "./user-preferences";

describe("user preferences contract", () => {
  const basePreferences = {
    timezone: null,
    locale: null,
    supportedLocales: ["en-US"],
    sendMode: "enter",
    cloudBrowserEnabledByDefault: true,
    chatResourcesEnabledByDefault: false,
    forYouCoverId: null,
    presentationFormat: null,
    debugRunUntil: null,
    theme: null,
    colorTheme: null,
    captureNetworkBodiesRemaining: 0,
    memoryInitialized: true,
  } satisfies UserPreferencesResponse;

  it("does not accept a network capture allowance as a preference update", () => {
    expect(
      updateUserPreferencesRequestSchema.safeParse({
        captureNetworkBodiesRemaining: 3,
      }).success,
    ).toBe(false);
  });

  it("accepts Indonesian as a user locale", () => {
    const preferences = userPreferencesResponseSchema.parse({
      ...basePreferences,
      locale: "id-ID",
      supportedLocales: ["en-US", "pt-BR", "id-ID"],
    });

    expect(preferences.locale).toBe("id-ID");
  });

  it("accepts the canonical Japanese locale", () => {
    expect(userLocaleSchema.parse("ja-JP")).toBe("ja-JP");
    expect(
      userPreferencesResponseSchema.parse({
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
      userPreferencesResponseSchema.parse({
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
      userPreferencesResponseSchema.parse({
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

    const preferences = userPreferencesResponseSchema.parse({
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

    const preferences = userPreferencesResponseSchema.parse({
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

        expect(userPreferencesResponseSchema.parse(response)).toStrictEqual(
          response,
        );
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
