import {
  USER_PREFERENCES_UNINITIALIZED,
  userLocaleSchema,
  userPreferencesContract,
  type UserLocale,
} from "@okouai/api-contracts/contracts/user-preferences";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import { DEFAULT_USER_TIMEZONE, isValidTimeZone } from "@okouai/core/timezone";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { command, computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import { syncSuggestionSchedules$ } from "../services/proactive-dispatch-state.service";
import { reconcileExistingMorningBrief$ } from "../services/morning-brief-preference.service";

import { badRequestMessage, conflict } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { initializeMemberMemory$ } from "../services/member-memory-initialization.service";
import {
  updateUserPreferences$,
  userPreferences,
} from "../services/user-data.service";

function isValidUserLocale(locale: string | null): locale is UserLocale {
  return locale !== null && userLocaleSchema.safeParse(locale).success;
}

const updateUserPreferencesBody$ = bodyResultOf(userPreferencesContract.update);

export const userPreferencesResponse$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const preferences = await get(
    userPreferences({ orgId: auth.orgId, userId: auth.userId }),
  );
  if (
    preferences.timezone === null ||
    !isValidTimeZone(preferences.timezone) ||
    !isValidUserLocale(preferences.locale)
  ) {
    return {
      status: 409 as const,
      body: {
        error: {
          code: USER_PREFERENCES_UNINITIALIZED,
          message: "User preferences require timezone or locale initialization",
        },
      },
    };
  }
  return {
    status: 200 as const,
    body: preferences,
  };
});

const featureSwitches$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);

const updateUserPreferencesInner$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<unknown> => {
    const auth = get(organizationAuthContext$);
    const body = await get(updateUserPreferencesBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    if (body.data.imagePreviewMode !== undefined) {
      const switches = await get(featureSwitches$);
      signal.throwIfAborted();
      if (!isFeatureEnabled(FeatureSwitchKey.ImagePreviewMode, switches)) {
        return badRequestMessage("Image preview mode is not enabled");
      }
    }
    if (body.data.shortcuts !== undefined) {
      if (auth.tokenType !== "session") {
        return badRequestMessage("Keyboard shortcuts require a human session");
      }
      const switches = await get(featureSwitches$);
      signal.throwIfAborted();
      if (!isFeatureEnabled(FeatureSwitchKey.CustomShortcuts, switches)) {
        return badRequestMessage("Keyboard shortcuts are not enabled");
      }
    }
    if (
      body.data.presentationFormat !== undefined &&
      auth.tokenType !== "session"
    ) {
      return badRequestMessage(
        "Presentation format preferences require a human session",
      );
    }
    if (
      body.data.threadRecentsCollapsed !== undefined ||
      body.data.threadRecentsExpandedRows !== undefined
    ) {
      const switches = await get(featureSwitches$);
      signal.throwIfAborted();
      if (!isFeatureEnabled(FeatureSwitchKey.ThreadRecents, switches)) {
        return badRequestMessage("Thread Recents is not enabled");
      }
    }
    if (body.data.debugRunDuration !== undefined) {
      if (
        auth.tokenType !== "session" ||
        !isFeatureEnabled(
          FeatureSwitchKey.OkouDebug,
          await get(featureSwitches$),
        )
      ) {
        return badRequestMessage(
          "Debug logging requires a human session with Okou Debug enabled",
        );
      }
      signal.throwIfAborted();
    }
    const result = await set(
      updateUserPreferences$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        preferences: body.data,
      },
      signal,
    );
    if (!result.ok) {
      return badRequestMessage(result.message);
    }
    if (body.data.timezone !== undefined) {
      await set(
        syncSuggestionSchedules$,
        { orgId: auth.orgId, userId: auth.userId },
        signal,
      );
      const reconciled = await set(
        reconcileExistingMorningBrief$,
        { orgId: auth.orgId, userId: auth.userId },
        signal,
      );
      if (reconciled === "conflict") {
        // Preferences are saved; the existing schedule still needs its new timezone.
        return conflict(
          "Morning Brief could not be reconciled. Retry the time zone update.",
        );
      }
    }
    return {
      status: 200 as const,
      body: result.data,
    };
  },
);

const initializeUserPreferencesBody$ = bodyResultOf(
  userPreferencesContract.initialize,
);
const fillMissingUserPreferenceFields$ = command(
  async (
    { set },
    identity: { readonly orgId: string; readonly userId: string },
    existing:
      | Pick<typeof orgMembersMetadata.$inferSelect, "timezone" | "locale">
      | undefined,
    requested: { readonly timezone?: string; readonly locale: UserLocale },
  ): Promise<
    | {
        readonly kind: "ok";
        readonly timezone: string | null;
        readonly locale: string | null;
      }
    | { readonly kind: "invalid-timezone" }
  > => {
    const existingTimezone = existing?.timezone ?? null;
    const existingLocale = existing?.locale ?? null;
    if (
      existingTimezone !== null &&
      isValidTimeZone(existingTimezone) &&
      isValidUserLocale(existingLocale)
    ) {
      return {
        kind: "ok",
        timezone: existingTimezone,
        locale: existingLocale,
      };
    }
    const timezoneMissing =
      !existingTimezone || !isValidTimeZone(existingTimezone);
    const localeMissing = !isValidUserLocale(existingLocale);
    const timezone = requested.timezone ?? DEFAULT_USER_TIMEZONE;
    const locale = requested.locale;
    if (!isValidTimeZone(timezone)) {
      return { kind: "invalid-timezone" };
    }
    const [stored] = await set(writeDb$)
      .insert(orgMembersMetadata)
      .values({
        ...identity,
        selectedModel: AUTO_SELECTED_MODEL,
        timezone: timezoneMissing ? timezone : existingTimezone,
        locale: localeMissing ? locale : existingLocale,
      })
      .onConflictDoUpdate({
        target: [orgMembersMetadata.orgId, orgMembersMetadata.userId],
        set: {
          ...(timezoneMissing && { timezone }),
          ...(localeMissing && { locale }),
        },
      })
      .returning({
        timezone: orgMembersMetadata.timezone,
        locale: orgMembersMetadata.locale,
      });
    return {
      kind: "ok",
      timezone: stored?.timezone ?? null,
      locale: stored?.locale ?? null,
    };
  },
);

const initializeUserPreferencesInner$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<unknown> => {
    const auth = get(organizationAuthContext$);
    const body = await get(initializeUserPreferencesBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const identity = { orgId: auth.orgId, userId: auth.userId };
    const [existing] = await set(writeDb$)
      .select({
        timezone: orgMembersMetadata.timezone,
        locale: orgMembersMetadata.locale,
      })
      .from(orgMembersMetadata)
      .where(
        and(
          eq(orgMembersMetadata.orgId, identity.orgId),
          eq(orgMembersMetadata.userId, identity.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    const writeOutcome = await set(
      fillMissingUserPreferenceFields$,
      identity,
      existing,
      body.data,
    );
    signal.throwIfAborted();
    if (writeOutcome.kind === "invalid-timezone") {
      return badRequestMessage("Invalid timezone");
    }
    // Existing members without memory are initialized here on demand; this
    // only creates missing memory or an empty HEAD and never rewrites content.
    await set(initializeMemberMemory$, identity, signal);
    signal.throwIfAborted();
    await set(syncSuggestionSchedules$, identity, signal);
    signal.throwIfAborted();
    // An unavailable brief does not invalidate initialized preferences. Its
    // Settings status and explicit retry remain the recovery surface.
    await set(reconcileExistingMorningBrief$, identity, signal);
    signal.throwIfAborted();
    const preferences = await get(userPreferences(identity));
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        ...preferences,
        timezone: writeOutcome.timezone,
        locale: writeOutcome.locale,
      },
    };
  },
);

const orgAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

export const userPreferencesRoutes: readonly RouteEntry[] = [
  {
    route: userPreferencesContract.initialize,
    handler: authRoute(orgAuth, initializeUserPreferencesInner$),
  },
  {
    route: userPreferencesContract.get,
    handler: authRoute(orgAuth, userPreferencesResponse$),
  },
  {
    route: userPreferencesContract.update,
    handler: authRoute(orgAuth, updateUserPreferencesInner$),
  },
];
