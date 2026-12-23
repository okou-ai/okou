import {
  CLIENT_TYPE_APP,
  CLIENT_TYPE_HEADER,
  CLIENT_TYPE_IOS,
} from "@okouai/api-contracts/contracts/client-headers";
import { command } from "ccstate";
import {
  featureSwitchesContract,
  type EnabledFeatureSwitchesResponse,
  type FeatureSwitchesResponse,
  type LabFeatureSwitchesResponse,
} from "@okouai/api-contracts/contracts/feature-switches";
import {
  getAllFeatureStates,
  getFeatureSwitchMetadata,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$, request$ } from "../context/hono";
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
  readonly clientType: string | undefined;
  readonly orgId: string;
  readonly userId: string;
  readonly switches: Record<string, boolean>;
}) {
  return {
    switches: params.switches,
    effectiveSwitches: {
      ...getAllFeatureStates({
        orgId: params.orgId,
        userId: params.userId,
        overrides: params.switches,
      }),
      // Surface: old app -> API. Pre-cutover iOS builds (< 0.94.2) still read
      // remoteDevices to choose Remote Devices controls. Remove once iOS
      // client-version floors exclude pre-cutover builds (#55971).
      remoteDevices: true,
      // Older mobile clients merge these responses after changing Lab settings.
      // Retire with the enabled-list entries once those builds are excluded.
      mailBatchSend: true,
      mailBounceStatus: true,
      // Installed iOS apps also refresh their effective settings from this response.
      // Remove once supported builds show batch approvals and Computers directly.
      ...(params.clientType === CLIENT_TYPE_IOS
        ? { remoteBatchApproval: true, computers: true }
        : {}),
    },
  };
}

const loadEffectiveFeatureSwitches$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const { overrides } = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    return {
      auth,
      overrides,
      effective: getAllFeatureStates({
        orgId: auth.orgId,
        userId: auth.userId,
        overrides,
      }),
    };
  },
);

const enabledFeatureSwitchesResponse$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<{
    readonly status: 200;
    readonly body: EnabledFeatureSwitchesResponse;
  }> => {
    const { effective } = await set(loadEffectiveFeatureSwitches$, signal);
    const enabled: string[] = Object.values(FeatureSwitchKey).filter((key) => {
      return effective[key];
    });
    // Pre-cleanup Web, native and Runner CLI builds interpret missing mail
    // keys as disabled. Remove after client floors and Runner drain exclude them.
    enabled.push("mailBatchSend", "mailBounceStatus");
    const clientType = get(request$).header(CLIENT_TYPE_HEADER);
    // Old Web builds treat missing entries as disabled. Remove after the
    // replacement App is live and the Web floor refreshes all older tabs.
    if (clientType === CLIENT_TYPE_APP) {
      enabled.push("accountSettingsDialog");
    }
    // Older Web tabs and iOS builds still gate the Computers destination.
    // Remove both markers when their version floors exclude gated clients.
    if (clientType === CLIENT_TYPE_APP || clientType === CLIENT_TYPE_IOS) {
      enabled.push("computers");
    }
    // Keep the shared enabled list stable until the Web and mobile floors
    // exclude builds that still gate batch reviews on this entry.
    enabled.push("remoteBatchApproval");
    // Installed iOS builds require these markers for @ mentions and Add to chat.
    // Remove when the iOS version floors exclude builds with either composer gate.
    if (clientType === CLIENT_TYPE_IOS) {
      enabled.push("iosComputerMentions", "iosComposerComputers");
    }
    return {
      status: 200 as const,
      body: {
        enabled:
          // Surface: old app -> API. Pre-cutover iOS builds (< 0.94.2) still read
          // remoteDevices to show Remote Devices surfaces instead of retired legacy
          // controls; new builds ignore unknown keys. Remove once iOS
          // client-version floors exclude pre-cutover builds (#55971).
          clientType === CLIENT_TYPE_IOS
            ? [...enabled, "remoteDevices"]
            : enabled,
      },
    };
  },
);

const labFeatureSwitchesResponse$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<{
    readonly status: 200;
    readonly body: LabFeatureSwitchesResponse;
  }> => {
    const { effective } = await set(loadEffectiveFeatureSwitches$, signal);
    const metadata = getFeatureSwitchMetadata();
    const items = Object.values(FeatureSwitchKey)
      .sort((a, b) => {
        return a.localeCompare(b, undefined, { sensitivity: "base" });
      })
      .map((key) => {
        const entry = metadata[key];
        return {
          key,
          enabled: effective[key],
          maintainer: entry.maintainer,
          description: entry.description,
          rolloutStage: entry.rolloutStage,
        };
      });
    return {
      status: 200 as const,
      body: { items },
    };
  },
);

const featureSwitchesResponse$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<{
    readonly status: 200;
    readonly body: FeatureSwitchesResponse;
  }> => {
    const { auth, overrides: switches } = await set(
      loadEffectiveFeatureSwitches$,
      signal,
    );
    return {
      status: 200 as const,
      body: featureSwitchResponseBody({
        clientType: get(request$).header(CLIENT_TYPE_HEADER),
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
        clientType: get(request$).header(CLIENT_TYPE_HEADER),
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
    route: featureSwitchesContract.enabled,
    handler: authRoute(
      { ...featureSwitchesAuthOptions, acceptAnySandboxCapability: true },
      enabledFeatureSwitchesResponse$,
    ),
  },
  {
    route: featureSwitchesContract.lab,
    handler: authRoute(featureSwitchesAuthOptions, labFeatureSwitchesResponse$),
  },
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
