import { memberMemories } from "@okouai/db/schema/member-memory";
import {
  AUTO_SELECTED_MODEL,
  isAutoSelectedModel,
} from "@okouai/core/auto-run-model";
import { command, computed, type Computed } from "ccstate";
import {
  colorThemeSchema,
  type ColorTheme,
  SUPPORTED_USER_LOCALES,
  type SendMode,
  themePreferenceSchema,
  type ThemePreference,
  type UserLocale,
  type UpdateUserPreferencesRequest,
  type UserPreferencesResponse,
  updateUserPreferencesRequestSchema,
} from "@okouai/api-contracts/contracts/user-preferences";
import {
  presentationOutputFormatSchema,
  type PresentationOutputFormat,
} from "@okouai/api-contracts/validators/presentation-output-format";
import type {
  ImageModelPreference,
  UpdateUserModelPreferenceRequest,
  UserModelPreferenceResponse,
} from "@okouai/api-contracts/contracts/user-model-preference";
import { isCatalogModelRunnable, modelCatalog$ } from "./model-catalog.service";
import {
  imageModelPreferenceFieldsFor,
  isImageModelId,
} from "@okouai/api-contracts/contracts/image-models";
import {
  modelSettingsSchema,
  withModelReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import type { ChatThreadServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { and, eq, sql } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { isValidTimeZone } from "../utils";
interface UserScopedQuery {
  readonly orgId: string;
  readonly userId: string;
}

type MemberPreferences = UserPreferencesResponse & {
  readonly presentationFormat: PresentationOutputFormat | null;
};

function parseSendMode(value: unknown): SendMode {
  return value === "cmd-enter" ? "cmd-enter" : "enter";
}

function parseThemePreference(value: unknown): ThemePreference | null {
  if (value === null) {
    return null;
  }
  return themePreferenceSchema.parse(value);
}

function parseColorTheme(value: unknown): ColorTheme | null {
  if (value === null) {
    return null;
  }
  return colorThemeSchema.parse(value);
}

function parseUserLocale(value: unknown): UserLocale | null {
  if (
    value === null ||
    value === "en-US" ||
    value === "pt-BR" ||
    value === "ja-JP" ||
    value === "ko-KR" ||
    value === "id-ID" ||
    value === "de-DE" ||
    value === "es-ES" ||
    value === "it-IT" ||
    value === "fr-FR" ||
    value === "hi-IN" ||
    value === "zh-Hans" ||
    value === "zh-Hant"
  ) {
    return value;
  }
  throw new Error(`Unexpected user locale: ${String(value)}`);
}

/**
 * The chat artifacts panel no longer opens on its own, so this preference is
 * retired: reads always answer `false`. Writes are no longer accepted.
 *
 * Rollout fallback. Surface: installed native readers of
 * `GET /api/user-preferences`. The web client floor already excludes the App
 * builds that read it, but iOS and Android register this response. Gate: a
 * native compatibility proof for each registered client; then remove this
 * constant and the contract field together.
 */
const RETIRED_CHAT_RESOURCES_PREFERENCE = false;

export function userPreferences({
  orgId,
  userId,
}: UserScopedQuery): Computed<Promise<MemberPreferences>> {
  return computed(async (get): Promise<MemberPreferences> => {
    const db = get(db$);
    const [[row], [memory]] = await Promise.all([
      db
        .select({
          timezone: orgMembersMetadata.timezone,
          locale: orgMembersMetadata.locale,
          sendMode: orgMembersMetadata.sendMode,
          cloudBrowserEnabledByDefault:
            orgMembersMetadata.cloudBrowserEnabledByDefault,
          theme: orgMembersMetadata.theme,
          colorTheme: orgMembersMetadata.colorTheme,
          forYouCoverId: orgMembersMetadata.forYouCoverId,
          captureNetworkBodiesRemaining:
            orgMembersMetadata.captureNetworkBodiesRemaining,
          presentationFormat: orgMembersMetadata.presentationFormat,
        })
        .from(orgMembersMetadata)
        .where(
          and(
            eq(orgMembersMetadata.orgId, orgId),
            eq(orgMembersMetadata.userId, userId),
          ),
        )
        .limit(1),
      db
        .select({ headVersionId: memberMemories.headVersionId })
        .from(memberMemories)
        .where(
          and(
            eq(memberMemories.orgId, orgId),
            eq(memberMemories.userId, userId),
          ),
        )
        .limit(1),
    ]);
    const memoryInitialized = (memory?.headVersionId ?? null) !== null;
    const presentationFormat = presentationOutputFormatSchema
      .nullable()
      .parse(row?.presentationFormat ?? null);

    if (!row) {
      return {
        timezone: null,
        locale: null,
        supportedLocales: [...SUPPORTED_USER_LOCALES],
        sendMode: "enter",
        cloudBrowserEnabledByDefault: true,
        chatResourcesEnabledByDefault: RETIRED_CHAT_RESOURCES_PREFERENCE,
        theme: null,
        colorTheme: null,
        forYouCoverId: null,
        captureNetworkBodiesRemaining: 0,
        memoryInitialized,
        presentationFormat,
      };
    }

    return {
      timezone: row.timezone,
      locale: parseUserLocale(row.locale),
      supportedLocales: [...SUPPORTED_USER_LOCALES],
      sendMode: parseSendMode(row.sendMode),
      cloudBrowserEnabledByDefault: row.cloudBrowserEnabledByDefault,
      chatResourcesEnabledByDefault: RETIRED_CHAT_RESOURCES_PREFERENCE,
      theme: parseThemePreference(row.theme),
      colorTheme: parseColorTheme(row.colorTheme),
      forYouCoverId: row.forYouCoverId,
      captureNetworkBodiesRemaining: row.captureNetworkBodiesRemaining ?? 0,
      memoryInitialized,
      presentationFormat,
    };
  });
}

export function userModelPreference({
  orgId,
  userId,
}: UserScopedQuery): Computed<Promise<UserModelPreferenceResponse>> {
  return computed(async (get): Promise<UserModelPreferenceResponse> => {
    const db = get(db$);
    const [row] = await db
      .select({
        selectedModel: orgMembersMetadata.selectedModel,
        modelSettings: orgMembersMetadata.modelSettings,
        serviceTier: orgMembersMetadata.serviceTier,
        selectedImageModel: orgMembersMetadata.selectedImageModel,
        updatedAt: orgMembersMetadata.updatedAt,
      })
      .from(orgMembersMetadata)
      .where(
        and(
          eq(orgMembersMetadata.orgId, orgId),
          eq(orgMembersMetadata.userId, userId),
        ),
      )
      .limit(1);

    // Only an active catalog model with a route is a current selection.
    const catalog = await get(modelCatalog$);
    const selectedModel =
      row?.selectedModel && isCatalogModelRunnable(catalog, row.selectedModel)
        ? row.selectedModel
        : null;
    const serviceTier: ChatThreadServiceTier | null =
      selectedModel && row?.serviceTier === "priority" ? row.serviceTier : null;
    // A model retired from the catalog reads as unset rather than throwing:
    // the column is not re-validated when the catalog changes.
    const imagePreference = imageModelPreferenceFieldsFor(
      row?.selectedImageModel,
    );
    const modelSettings = modelSettingsSchema.parse(row?.modelSettings ?? {});
    return {
      selectedModel,
      modelSettings,
      serviceTier,
      ...imagePreference,
      updatedAt:
        selectedModel ||
        imagePreference.selectedImageModel ||
        imagePreference.selectedExpandedImageModel ||
        Object.keys(modelSettings).length > 0
          ? (row?.updatedAt.toISOString() ?? null)
          : null,
    };
  });
}

interface UpdateUserPreferencesArgs extends UserScopedQuery {
  readonly preferences: UpdateUserPreferencesRequest;
}

type UpdateUserPreferencesResult =
  | { readonly ok: true; readonly data: MemberPreferences }
  | { readonly ok: false; readonly message: string };

type StoredUserPreferences = Omit<MemberPreferences, "theme" | "colorTheme"> & {
  readonly theme: ThemePreference | null;
  readonly colorTheme: ColorTheme | null;
};

function mergeUserPreferences(
  existing: MemberPreferences,
  preferences: UpdateUserPreferencesRequest,
): StoredUserPreferences {
  return {
    timezone: preferences.timezone ?? existing.timezone,
    locale: preferences.locale ?? existing.locale,
    supportedLocales: [...SUPPORTED_USER_LOCALES],
    sendMode: preferences.sendMode ?? existing.sendMode,
    cloudBrowserEnabledByDefault:
      preferences.cloudBrowserEnabledByDefault ??
      existing.cloudBrowserEnabledByDefault,
    chatResourcesEnabledByDefault: RETIRED_CHAT_RESOURCES_PREFERENCE,
    theme: preferences.theme ?? existing.theme ?? null,
    colorTheme: preferences.colorTheme ?? existing.colorTheme ?? null,
    forYouCoverId:
      preferences.forYouCoverId === undefined
        ? existing.forYouCoverId
        : preferences.forYouCoverId,
    captureNetworkBodiesRemaining:
      preferences.captureNetworkBodiesRemaining ??
      existing.captureNetworkBodiesRemaining,
    memoryInitialized: existing.memoryInitialized,
    presentationFormat:
      preferences.presentationFormat ?? existing.presentationFormat,
  };
}

function userPreferenceUpdateColumns(
  preferences: UpdateUserPreferencesRequest,
): Partial<typeof orgMembersMetadata.$inferInsert> {
  return {
    ...(preferences.timezone !== undefined && {
      timezone: preferences.timezone,
    }),
    ...(preferences.locale !== undefined && { locale: preferences.locale }),
    ...(preferences.sendMode !== undefined && {
      sendMode: preferences.sendMode,
    }),
    ...(preferences.cloudBrowserEnabledByDefault !== undefined && {
      cloudBrowserEnabledByDefault: preferences.cloudBrowserEnabledByDefault,
    }),
    ...(preferences.theme !== undefined && { theme: preferences.theme }),
    ...(preferences.colorTheme !== undefined && {
      colorTheme: preferences.colorTheme,
    }),
    ...(preferences.forYouCoverId !== undefined && {
      forYouCoverId: preferences.forYouCoverId,
    }),
    ...(preferences.presentationFormat !== undefined && {
      presentationFormat: preferences.presentationFormat,
    }),
    ...(preferences.captureNetworkBodiesRemaining !== undefined && {
      captureNetworkBodiesRemaining: preferences.captureNetworkBodiesRemaining,
    }),
  };
}

export const updateUserPreferences$ = command(
  async (
    { get, set },
    args: UpdateUserPreferencesArgs,
    signal: AbortSignal,
  ): Promise<UpdateUserPreferencesResult> => {
    if (
      args.preferences.timezone !== undefined &&
      !isValidTimeZone(args.preferences.timezone)
    ) {
      return {
        ok: false,
        message: "Invalid request",
      };
    }

    const existing = await get(
      userPreferences({ orgId: args.orgId, userId: args.userId }),
    );
    signal.throwIfAborted();

    const parsed = updateUserPreferencesRequestSchema.safeParse(
      args.preferences,
    );
    if (!parsed.success) {
      return { ok: false, message: "At least one preference must be provided" };
    }
    const preferences = parsed.data;
    const merged = mergeUserPreferences(existing, preferences);

    const updatedAt = nowDate();
    const writeDb = set(writeDb$);
    await writeDb
      .insert(orgMembersMetadata)
      .values({
        orgId: args.orgId,
        userId: args.userId,
        selectedModel: AUTO_SELECTED_MODEL,
        timezone: merged.timezone,
        locale: merged.locale,
        sendMode: merged.sendMode,
        cloudBrowserEnabledByDefault: merged.cloudBrowserEnabledByDefault,
        theme: merged.theme,
        colorTheme: merged.colorTheme,
        forYouCoverId: merged.forYouCoverId,
        presentationFormat: merged.presentationFormat,
        captureNetworkBodiesRemaining: merged.captureNetworkBodiesRemaining,
        createdAt: updatedAt,
        updatedAt,
      })
      .onConflictDoUpdate({
        target: [orgMembersMetadata.orgId, orgMembersMetadata.userId],
        set: {
          ...userPreferenceUpdateColumns(preferences),
          updatedAt,
        },
      });
    signal.throwIfAborted();

    return {
      ok: true,
      data: merged,
    };
  },
);

/**
 * Columns the request writes. Each preference maps to its own columns, so one
 * being cleared can never blank another that the same request also set.
 */
function userModelPreferenceColumns(
  preference: ModelPreferenceWrite,
): Partial<typeof orgMembersMetadata.$inferInsert> {
  const imageModel = preference.selectedImageModel;
  const selectedImageModel = isImageModelId(imageModel) ? imageModel : null;
  if (!("selectedModel" in preference)) {
    return { selectedImageModel };
  }
  return {
    // Nullable PR1 intents and canonical Auto both write the explicit selection.
    ...(preference.selectedModel === null ||
    isAutoSelectedModel(preference.selectedModel)
      ? { selectedModel: AUTO_SELECTED_MODEL, serviceTier: null }
      : {
          selectedModel: preference.selectedModel,
          serviceTier: preference.serviceTier,
        }),
    ...(preference.modelSettingsPatch === undefined
      ? {}
      : {
          modelSettings: withModelReasoningEffort(
            {},
            preference.modelSettingsPatch,
          ),
        }),
    // Absent means "leave it alone"; null clears the image default.
    ...("selectedImageModel" in preference ? { selectedImageModel } : {}),
  };
}

type ModelPreferenceWrite =
  UpdateUserModelPreferenceRequest | ImageModelPreference;

interface UserModelPreferenceWriteArgs extends UserScopedQuery {
  readonly preference: ModelPreferenceWrite;
}

const writeUserModelPreference$ = command(
  async (
    { set },
    args: UserModelPreferenceWriteArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const writeDb = set(writeDb$);
    const updatedAt = nowDate();
    const columns = userModelPreferenceColumns(args.preference);
    const modelSettingsPatch =
      "modelSettingsPatch" in args.preference
        ? args.preference.modelSettingsPatch
        : undefined;
    await writeDb
      .insert(orgMembersMetadata)
      .values({
        orgId: args.orgId,
        userId: args.userId,
        selectedModel: AUTO_SELECTED_MODEL,
        ...columns,
        createdAt: updatedAt,
        updatedAt,
      })
      .onConflictDoUpdate({
        target: [orgMembersMetadata.orgId, orgMembersMetadata.userId],
        set: {
          ...columns,
          ...(modelSettingsPatch === undefined
            ? {}
            : {
                modelSettings: sql`${orgMembersMetadata.modelSettings} || jsonb_build_object(
                cast(${modelSettingsPatch.model} as text),
                COALESCE(${orgMembersMetadata.modelSettings} -> cast(${modelSettingsPatch.model} as text), '{}'::jsonb)
                  || jsonb_build_object('effort', cast(${modelSettingsPatch.effort} as text))
              )`,
              }),
          updatedAt,
        },
      });
    signal.throwIfAborted();
  },
);

export const updateUserModelPreference$ = command(
  async (
    { get, set },
    args: UserModelPreferenceWriteArgs,
    signal: AbortSignal,
  ): Promise<UserModelPreferenceResponse> => {
    await set(writeUserModelPreference$, args, signal);
    return get(userModelPreference({ orgId: args.orgId, userId: args.userId }));
  },
);
