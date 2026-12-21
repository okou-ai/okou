import { enum as zEnum, type infer as zInfer } from "zod";

export const DEBUG_RUN_DURATIONS = ["1min", "5min", "1h", "24h", "7d"] as const;

export const COLOR_THEMES = [
  // The product's own palette. The App clears palette attributes for it and
  // uses the shared semantic tokens as they are.
  "default",
  "golden-hour",
  "citrus-spark",
  "berry-blush",
  "cotton-sky",
  "blue-horizon",
  "daydream",
  "deep-lagoon",
] as const;
export const colorThemeSchema = zEnum(COLOR_THEMES);
export type ColorTheme = zInfer<typeof colorThemeSchema>;

export const SUPPORTED_USER_LOCALES = [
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
  // Chinese is split by script rather than by region: Simplified and
  // Traditional are not interchangeable for a reader, and a zh-TW browser must
  // not resolve to the Simplified bundle.
  "zh-Hans",
  "zh-Hant",
] as const;
export const userLocaleSchema = zEnum(SUPPORTED_USER_LOCALES);
export type UserLocale = zInfer<typeof userLocaleSchema>;
export const DEFAULT_USER_LOCALE = "en-US" satisfies UserLocale;
