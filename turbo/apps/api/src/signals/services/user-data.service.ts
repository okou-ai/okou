import { memberMemories } from "@okouai/db/schema/member-memory";
import {
  AUTO_SELECTED_MODEL,
  isAutoSelectedModel,
} from "@okouai/core/auto-run-model";
import { command, computed, type Computed } from "ccstate";
import {
  colorThemeSchema,
  SUPPORTED_USER_LOCALES,
  type SendMode,
  themePreferenceSchema,
  userLocaleSchema,
  type UpdateUserPreferencesRequest,
  type UserPreferences,
} from "@okouai/api-contracts/contracts/user-preferences";
import { presentationOutputFormatSchema } from "@okouai/api-contracts/validators/presentation-output-format";
import type {
  ImageModelPreference,
  UpdateUserModelPreferenceRequest,
  UserModelPreferenceResponse,
} from "@okouai/api-contracts/contracts/user-model-preference";
import { isCatalogModelRunnable, modelCatalog$ } from "./model-catalog.service";
import {
  imageModelPreferenceFieldsFor,
  imageModelPreferenceId,
  currentImageModelId,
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

function serializeDeadline(deadline: Date | null | undefined): string | null {
  return deadline?.toISOString() ?? null;
}

function parseSendMode(value: unknown): SendMode {
  return value === "cmd-enter" ? "cmd-enter" : "enter";
}

function parseLocale(locale: string | null | undefined) {
  return userLocaleSchema.nullable().parse(locale ?? null);
}

export function userPreferences({
  orgId,
  userId,
}: UserScopedQuery): Computed<Promise<UserPreferences>> {
  return computed(async (get): Promise<UserPreferences> => {
    const db = get(db$);
    const [joined] = await db
      .select({
        debugRunUntil: orgMembersMetadata.debugRunUntil,
        timezone: orgMembersMetadata.timezone,
        locale: orgMembersMetadata.locale,
        sendMode: orgMembersMetadata.sendMode,
        shortcuts: orgMembersMetadata.shortcuts,
        theme: orgMembersMetadata.theme,
        colorTheme: orgMembersMetadata.colorTheme,
        forYouCoverId: orgMembersMetadata.forYouCoverId,
        layout: {
          imagePreviewMode: orgMembersMetadata.imagePreviewMode,
          threadRecentsCollapsed: orgMembersMetadata.threadRecentsCollapsed,
          threadRecentsExpandedRows:
            orgMembersMetadata.threadRecentsExpandedRows,
        },
        presentationFormat: orgMembersMetadata.presentationFormat,
        headVersionId: memberMemories.headVersionId,
      })
      .from(sql`(select 1) as s`)
      .leftJoin(
        orgMembersMetadata,
        and(
          eq(orgMembersMetadata.orgId, orgId),
          eq(orgMembersMetadata.userId, userId),
        ),
      )
      .leftJoin(
        memberMemories,
        and(eq(memberMemories.orgId, orgId), eq(memberMemories.userId, userId)),
      );
    return {
      debugRunUntil: serializeDeadline(joined?.debugRunUntil),
      timezone: joined?.timezone ?? null,
      locale: parseLocale(joined?.locale),
      supportedLocales: [...SUPPORTED_USER_LOCALES],
      sendMode: parseSendMode(joined?.sendMode),
      shortcuts: joined?.shortcuts ?? {},
      cloudBrowserEnabledByDefault: true,
      theme: themePreferenceSchema.nullable().parse(joined?.theme ?? null),
      colorTheme: colorThemeSchema.nullable().parse(joined?.colorTheme ?? null),
      forYouCoverId: joined?.forYouCoverId ?? null,
      ...(joined?.layout ?? {
        imagePreviewMode: "sidebar",
        threadRecentsCollapsed: true,
        threadRecentsExpandedRows: 3,
      }),
      memoryInitialized: (joined?.headVersionId ?? null) !== null,
      presentationFormat: presentationOutputFormatSchema
        .nullable()
        .parse(joined?.presentationFormat ?? null),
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
    for (const hidden of catalog.hiddenModels) {
      delete modelSettings[hidden];
    }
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
  | { readonly ok: true; readonly data: UserPreferences }
  | { readonly ok: false; readonly message: string };

function userPreferenceColumns(preferences: UpdateUserPreferencesRequest) {
  return {
    ...(preferences.timezone !== undefined && {
      timezone: preferences.timezone,
    }),
    ...(preferences.locale !== undefined && { locale: preferences.locale }),
    ...(preferences.sendMode !== undefined && {
      sendMode: preferences.sendMode,
    }),
    ...(preferences.imagePreviewMode !== undefined && {
      imagePreviewMode: preferences.imagePreviewMode,
    }),
    ...(preferences.theme !== undefined && { theme: preferences.theme }),
    ...(preferences.colorTheme !== undefined && {
      colorTheme: preferences.colorTheme,
    }),
    ...(preferences.forYouCoverId !== undefined && {
      forYouCoverId: preferences.forYouCoverId,
    }),
    ...(preferences.threadRecentsCollapsed !== undefined && {
      threadRecentsCollapsed: preferences.threadRecentsCollapsed,
    }),
    ...(preferences.threadRecentsExpandedRows !== undefined && {
      threadRecentsExpandedRows: preferences.threadRecentsExpandedRows,
    }),
    ...(preferences.presentationFormat !== undefined && {
      presentationFormat: preferences.presentationFormat,
    }),
  } satisfies Partial<typeof orgMembersMetadata.$inferInsert>;
}

const debugRunDurationMs = Object.freeze({
  "1min": 60_000,
  "5min": 5 * 60_000,
  "1h": 3_600_000,
  "24h": 24 * 3_600_000,
  "7d": 7 * 24 * 3_600_000,
});

export const updateUserPreferences$ = command(
  async (
    { get, set },
    args: UpdateUserPreferencesArgs,
    signal: AbortSignal,
  ): Promise<UpdateUserPreferencesResult> => {
    const { orgId, userId, preferences } = args;
    if (
      preferences.timezone !== undefined &&
      !isValidTimeZone(preferences.timezone)
    ) {
      return {
        ok: false,
        message: "Invalid request",
      };
    }

    const existing = await get(userPreferences({ orgId, userId }));
    signal.throwIfAborted();

    const changes = userPreferenceColumns(preferences);
    const updatedAt = nowDate();
    const debugRunUntil =
      preferences.debugRunDuration === undefined
        ? undefined
        : new Date(
            updatedAt.getTime() +
              debugRunDurationMs[preferences.debugRunDuration],
          );
    const columns = { ...changes, debugRunUntil, updatedAt };
    const edited = preferences.shortcuts;
    const patch =
      edited && Object.keys(edited.overrides).length > 0
        ? { [edited.platform]: edited.overrides }
        : {};
    // Replace only this platform, even if another client edited its own
    // shortcuts after the read above. Reset removes the platform key.
    const [saved] = await set(writeDb$)
      .insert(orgMembersMetadata)
      .values({
        orgId,
        userId,
        selectedModel: AUTO_SELECTED_MODEL,
        ...columns,
        shortcuts: patch,
        createdAt: updatedAt,
      })
      .onConflictDoUpdate({
        target: [orgMembersMetadata.orgId, orgMembersMetadata.userId],
        set: {
          ...columns,
          ...(edited && {
            shortcuts: sql`(${orgMembersMetadata.shortcuts} - ${edited.platform}::text) || ${JSON.stringify(patch)}::jsonb`,
          }),
        },
      })
      .returning({ shortcuts: orgMembersMetadata.shortcuts });
    signal.throwIfAborted();
    if (!saved) {
      throw new Error("User preference upsert returned no row");
    }

    return {
      ok: true,
      data: {
        ...existing,
        ...changes,
        shortcuts: saved.shortcuts,
        debugRunUntil:
          serializeDeadline(debugRunUntil) ?? existing.debugRunUntil,
      },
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
  const current = currentImageModelId(preference.selectedImageModel);
  const selectedImageModel = current && imageModelPreferenceId(current);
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
