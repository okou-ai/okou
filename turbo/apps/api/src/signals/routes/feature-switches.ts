import {
  CLIENT_TYPE_ANDROID,
  CLIENT_TYPE_APP,
  CLIENT_TYPE_CLI,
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

// Web and Android enforce the replacement builds. Sandbox CLIs also ship
// without the old gates. Keep the existing response for unidentified callers.
function usesRegisteredSwitchesOnly(clientType: string | undefined) {
  return (
    clientType === CLIENT_TYPE_APP ||
    clientType === CLIENT_TYPE_ANDROID ||
    clientType === CLIENT_TYPE_CLI
  );
}

// App 1.5.0, Android 0.235.0 and installed iOS clients gate artifacts on
// startup membership and Lab refresh. App 1.13.0, Android 0.242.0 and iOS
// 0.155.0 still do this for computers. Connector readers also include App
// 1.15.0 and the corresponding Android and iOS builds. Retire each key
// from both responses once enforced floors exclude its last gated readers.
function readsDirectorySwitches(clientType: string | undefined) {
  return (
    clientType === CLIENT_TYPE_APP ||
    clientType === CLIENT_TYPE_ANDROID ||
    clientType === CLIENT_TYPE_IOS
  );
}

function featureSwitchResponseBody(params: {
  readonly clientType: string | undefined;
  readonly orgId: string;
  readonly userId: string;
  readonly switches: Record<string, boolean>;
}) {
  const { clientType, orgId, userId, switches } = params;
  const effectiveSwitches = {
    ...getAllFeatureStates({
      orgId,
      userId,
      overrides: switches,
    }),
    ...(readsDirectorySwitches(clientType)
      ? {
          artifactLocalSync: true,
          remoteDeviceLocalSync: true,
          connectorLocalSync: true,
        }
      : {}),
  };
  if (usesRegisteredSwitchesOnly(clientType)) {
    return { switches, effectiveSwitches };
  }
  return {
    switches,
    effectiveSwitches: {
      ...effectiveSwitches,
      // Retain the installed clients' Lab refresh keys alongside their enabled
      // list until the iOS floors cover the replacements (#55971, #58189).
      remoteDevices: true,
      mailBatchSend: true,
      mailBounceStatus: true,
      // Surface: old app -> API. Pre-cleanup iOS and unidentified builds read
      // markdownHtmlPreview from effectiveSwitches. Remove after replacement
      // builds are live and enforced client floors exclude older readers (#60592).
      markdownHtmlPreview: true,
      // Installed iOS apps also refresh their effective settings from this response.
      // Remove once supported builds show batch approvals and Computers directly.
      ...(clientType === CLIENT_TYPE_IOS
        ? {
            remoteBatchApproval: true,
            computers: true,
            // Lab refresh on iOS replaces the startup list. Remove together
            // with the matching enabled keys after the iOS floors advance.
            composerImageCategories: true,
            composerVoiceOnly: true,
            presentationColorThemes: true,
          }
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
    const clientType = get(request$).header(CLIENT_TYPE_HEADER);
    if (readsDirectorySwitches(clientType)) {
      enabled.push(
        "artifactLocalSync",
        "remoteDeviceLocalSync",
        "connectorLocalSync",
      );
    }
    if (clientType === CLIENT_TYPE_APP) {
      // Old Web -> new API: open tabs interpret a missing key as disabled.
      // Remove these entries once the replacement Web build is live and
      // the enforced Web floor excludes all earlier readers (including #60590).
      enabled.push(
        "composerWebsiteCategories",
        "developerOnboarding",
        "holidayTemplates",
        "newyear",
        "smoothMailDraftExpansion",
        "terminalColorThemes",
      );
    }
    // Web and iOS read membership at startup. Retire these entries once both
    // enforced floors exclude the last builds with gated composer controls.
    if (clientType === CLIENT_TYPE_APP || clientType === CLIENT_TYPE_IOS) {
      enabled.push(
        "composerImageCategories",
        "composerVoiceOnly",
        "presentationColorThemes",
      );
    }
    if (clientType !== CLIENT_TYPE_ANDROID && clientType !== CLIENT_TYPE_CLI) {
      // Surface: old app -> API. Pre-cleanup Web, iOS, and unidentified builds
      // treat a missing markdownHtmlPreview entry as disabled. Android follows
      // its pre-launch floor policy without a shim. Remove after replacement
      // Web and iOS builds are live and enforced floors exclude older readers (#60592).
      enabled.push("markdownHtmlPreview");
    }
    if (!usesRegisteredSwitchesOnly(clientType)) {
      enabled.push("mailBatchSend", "mailBounceStatus");
      if (clientType === CLIENT_TYPE_IOS) {
        // Installed iOS builds still gate Computers and its composer entries.
        // Retire these keys when the iOS floors exclude those readers (#58202).
        enabled.push(
          "computers",
          "remoteBatchApproval",
          "iosComputerMentions",
          "iosComposerComputers",
          "remoteDevices",
        );
      } else {
        enabled.push("remoteBatchApproval");
      }
    }
    return { status: 200 as const, body: { enabled } };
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
    set(setResHeader$, "Cache-Control", "private, no-store");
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
