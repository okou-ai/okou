import {
  shortcutPreferencesSchema,
  shortcutUpdateSchema,
} from "../validators/keyboard-shortcuts";
import {
  array,
  boolean,
  iso,
  literal,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import { initContract, authHeadersSchema } from "./base";
import { apiErrorSchema } from "./errors";
import { RECENT_CHAT_THREAD_LIMIT } from "../validators/chat-threads";
import { presentationOutputFormatSchema } from "../validators/presentation-output-format";
import {
  colorThemeSchema,
  DEBUG_RUN_DURATIONS,
  userLocaleSchema,
} from "../validators/user-preferences";
export {
  COLOR_THEMES,
  colorThemeSchema,
  type ColorTheme,
  DEFAULT_USER_LOCALE,
  type UserLocale,
  userLocaleSchema,
  SUPPORTED_USER_LOCALES,
} from "../validators/user-preferences";

const c = initContract();

/**
 * User preferences schemas (shared across contracts)
 */
export const sendModeSchema = zEnum(["enter", "cmd-enter"]);
export type SendMode = zInfer<typeof sendModeSchema>;

const imagePreviewModeSchema = zEnum(["dialog", "sidebar"]);
export type ImagePreviewMode = zInfer<typeof imagePreviewModeSchema>;

export const themePreferenceSchema = zEnum(["light", "dark", "system"]);
export type ThemePreference = zInfer<typeof themePreferenceSchema>;

// Zero visible rows means collapsed. Preserve the height to restore on open.
const threadRecentsExpandedRowsSchema = number()
  .int()
  .min(1)
  .max(RECENT_CHAT_THREAD_LIMIT);

export const userPreferencesSchema = object({
  timezone: string().nullable(),
  locale: userLocaleSchema.nullable(),
  supportedLocales: array(userLocaleSchema),
  shortcuts: shortcutPreferencesSchema.optional(),
  sendMode: sendModeSchema,
  imagePreviewMode: imagePreviewModeSchema.optional(),
  cloudBrowserEnabledByDefault: boolean(),
  theme: themePreferenceSchema.nullable(),
  colorTheme: colorThemeSchema.nullable(),
  presentationFormat: presentationOutputFormatSchema.nullable(),
  forYouCoverId: string().min(1).max(64).nullable(),
  threadRecentsCollapsed: boolean(),
  threadRecentsExpandedRows: threadRecentsExpandedRowsSchema,
  debugRunUntil: iso.datetime().nullable(),
  // False until this member's memory storage has a HEAD. The Web App then
  // calls the idempotent initialize route before starting runs; run creation
  // fails for a member without memory.
  memoryInitialized: boolean(),
});

export type UserPreferences = zInfer<typeof userPreferencesSchema>;

export const USER_PREFERENCES_UNINITIALIZED =
  "USER_PREFERENCES_UNINITIALIZED" as const;

export const updateUserPreferencesRequestSchema = object({
  timezone: string().min(1).optional(),
  locale: userLocaleSchema.optional(),
  shortcuts: shortcutUpdateSchema.optional(),
  sendMode: sendModeSchema.optional(),
  imagePreviewMode: imagePreviewModeSchema.optional(),
  cloudBrowserEnabledByDefault: boolean().optional(),
  theme: themePreferenceSchema.optional(),
  colorTheme: colorThemeSchema.optional(),
  presentationFormat: presentationOutputFormatSchema.optional(),
  forYouCoverId: string().min(1).max(64).nullable().optional(),
  threadRecentsCollapsed: boolean().optional(),
  threadRecentsExpandedRows: threadRecentsExpandedRowsSchema.optional(),
  debugRunDuration: zEnum(DEBUG_RUN_DURATIONS).optional(),
}).refine(
  (data) => {
    return Object.values(data).some((value) => {
      return value !== undefined;
    });
  },
  {
    message: "At least one preference must be provided",
  },
);

export type UpdateUserPreferencesRequest = zInfer<
  typeof updateUserPreferencesRequestSchema
>;

export const userPreferencesContract = c.router({
  initialize: {
    method: "POST",
    path: "/api/user-preferences/initialize",
    headers: authHeadersSchema,
    body: object({
      timezone: string().min(1).optional(),
      locale: userLocaleSchema,
    }),
    responses: {
      200: userPreferencesSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Initialize missing timezone, locale and member memory",
  },
  get: {
    method: "GET",
    path: "/api/user-preferences",
    headers: authHeadersSchema,
    responses: {
      200: userPreferencesSchema,
      409: object({
        error: object({
          code: literal(USER_PREFERENCES_UNINITIALIZED),
          message: string(),
        }),
      }),
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get user preferences",
  },
  update: {
    method: "POST",
    path: "/api/user-preferences",
    headers: authHeadersSchema,
    body: updateUserPreferencesRequestSchema,
    responses: {
      200: userPreferencesSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Update user preferences",
  },
});

export type UserPreferencesContract = typeof userPreferencesContract;
