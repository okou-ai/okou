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
      // Older iOS builds require this response field to review and apply batches.
      batchConnectorPermissions: true,
      // Older clients use this field to choose the member policy controls (#50170).
      memberConnectorAccountAccess: true,
      // Surface: old web/app -> API. Pre-cutover Web and iOS builds still read
      // remoteDevices to choose Remote Devices controls. Remove once
      // replacement Web and iOS builds are live and client-version floors
      // exclude pre-cutover builds (#55971).
      remoteDevices: true,
    },
  };
}

const enabledFeatureSwitchesResponse$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<{
    readonly status: 200;
    readonly body: EnabledFeatureSwitchesResponse;
  }> => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const { overrides } = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    const effective = getAllFeatureStates({
      orgId: auth.orgId,
      userId: auth.userId,
      overrides,
    });
    const enabled = Object.values(FeatureSwitchKey).filter((key) => {
      return effective[key];
    });
    const clientType = get(request$).header(CLIENT_TYPE_HEADER);
    const compatibilityEnabled = [
      // Pre-cutover App bundles (including 0.1266.0) select v2 using this
      // key. New bundles ignore unknown keys. Remove once the Web floor
      // requires a v2-only bundle (#55759).
      ...(clientType === CLIENT_TYPE_APP ? ["nodeTunnel"] : []),
      // Surface: old web/app -> API. Pre-cutover Web and iOS builds read
      // remoteDevices to show Remote Devices surfaces instead of retired legacy
      // controls; new builds ignore unknown keys. Remove once replacement Web
      // and iOS builds are live and client-version floors exclude pre-cutover
      // builds (#55971).
      ...(clientType === CLIENT_TYPE_APP || clientType === CLIENT_TYPE_IOS
        ? ["remoteDevices"]
        : []),
    ];
    return {
      status: 200 as const,
      body: {
        enabled: [...enabled, ...compatibilityEnabled],
      },
    };
  },
);

const labFeatureSwitchesResponse$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<{
    readonly status: 200;
    readonly body: LabFeatureSwitchesResponse;
  }> => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const { overrides } = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    const effective = getAllFeatureStates({
      orgId: auth.orgId,
      userId: auth.userId,
      overrides,
    });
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
