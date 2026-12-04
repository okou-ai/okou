import { command } from "ccstate";
import {
  featureSwitchesContract,
  type FeatureSwitchesResponse,
} from "@okouai/api-contracts/contracts/feature-switches";
import {
  getAllFeatureStates,
  isFeatureSwitchAvailable,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isStaffOrg } from "@okouai/core/staff-org";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import {
  deleteUserFeatureSwitches$,
  updateUserFeatureSwitches$,
  loadUserFeatureSwitchContext$,
} from "../services/feature-switches.service";

const featureSwitchesAuthOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

function featureSwitchResponseBody(params: {
  readonly orgId: string;
  readonly userId: string;
  readonly switches: Record<string, boolean>;
}) {
  const switches = { ...params.switches };
  if (!isFeatureSwitchAvailable(FeatureSwitchKey.MailBatchSend, params)) {
    delete switches[FeatureSwitchKey.MailBatchSend];
  }
  if (!isStaffOrg(params.orgId)) {
    delete switches[FeatureSwitchKey.GeminiAntigravity];
  }
  return {
    switches,
    effectiveSwitches: {
      ...getAllFeatureStates({
        orgId: params.orgId,
        userId: params.userId,
        overrides: switches,
      }),
      // Already-open gift pages check this field before submitting a code.
      // Remove once those unversioned clients and their rollback builds retire.
      giftRedemptionPage: true,
      // Installed CLI builds require this field before calling the domain API.
      // Remove after those Runner builds drain and leave the rollback window.
      hostedSiteCustomDomains: true,
      // Older iOS builds require this response field to review and apply batches.
      batchConnectorPermissions: true,
      // Older clients use this field to choose the member policy controls (#50170).
      memberConnectorAccountAccess: true,
      // Older App builds use this field to show the format preference. Remove
      // once the App floor excludes builds that still read it (#53169).
      presentationOutputFormat: true,
      // Older web apps read this to show the Email card and resume signed links.
      // Remove once the App floor and rollback builds exclude those readers (#54161).
      emailIntegration: true,
    },
  };
}

const featureSwitchesResponse$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<{
    readonly status: 200;
    readonly body: FeatureSwitchesResponse;
  }> => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const { overrides: switches } = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: featureSwitchResponseBody({
        orgId: auth.orgId,
        userId: auth.userId,
        switches,
      }),
    };
  },
);

const updateFeatureSwitchesBody$ = bodyResultOf(featureSwitchesContract.update);

const updateFeatureSwitchesInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(updateFeatureSwitchesBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    if (
      bodyResult.data.switches[FeatureSwitchKey.MailBatchSend] !== undefined &&
      !isFeatureSwitchAvailable(FeatureSwitchKey.MailBatchSend, auth)
    ) {
      return {
        status: 403 as const,
        body: {
          error: {
            message: "This feature is not available for this account.",
            code: "FORBIDDEN",
          },
        },
      };
    }
    if (
      bodyResult.data.switches[FeatureSwitchKey.GeminiAntigravity] &&
      !isStaffOrg(auth.orgId)
    ) {
      return {
        status: 403 as const,
        body: {
          error: {
            message: "The Antigravity pilot is limited to staff workspaces.",
            code: "FORBIDDEN",
          },
        },
      };
    }
    const switches = await set(
      updateUserFeatureSwitches$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        switches: bodyResult.data.switches,
      },
      signal,
    );

    return {
      status: 200 as const,
      body: featureSwitchResponseBody({
        orgId: auth.orgId,
        userId: auth.userId,
        switches,
      }),
    };
  },
);

const deleteFeatureSwitchesInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    await set(
      deleteUserFeatureSwitches$,
      { orgId: auth.orgId, userId: auth.userId },
      signal,
    );
    return { status: 200 as const, body: { deleted: true as const } };
  },
);

export const featureSwitchesRoutes: readonly RouteEntry[] = [
  {
    route: featureSwitchesContract.get,
    handler: authRoute(
      { ...featureSwitchesAuthOptions, acceptAnySandboxCapability: true },
      featureSwitchesResponse$,
    ),
  },
  {
    route: featureSwitchesContract.update,
    handler: authRoute(featureSwitchesAuthOptions, updateFeatureSwitchesInner$),
  },
  {
    route: featureSwitchesContract.delete,
    handler: authRoute(featureSwitchesAuthOptions, deleteFeatureSwitchesInner$),
  },
];
