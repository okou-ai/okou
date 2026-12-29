import { authContract } from "../contracts/auth";
import {
  computerUseHostsContract,
  computerUseSessionHostsContract,
  deviceNodeContract,
} from "../contracts/computer-use";
import { desktopUpdatesContract } from "../contracts/desktop-updates";
import { featureSwitchesContract } from "../contracts/feature-switches";
import { nodeTunnelContract } from "../contracts/node-tunnel";
import { orgContract } from "../contracts/org-routes";
import { personalModelProvidersMainContract } from "../contracts/personal-model-providers";
import { platformRealtimeTokenContract } from "../contracts/realtime";
import { remoteDevicesContract } from "../contracts/remote-devices";

export interface SwiftRouteLike {
  readonly method?: unknown;
  readonly path?: unknown;
  readonly summary?: unknown;
}

export interface SwiftRouteBinding {
  readonly swiftName: string;
  readonly route: SwiftRouteLike;
}

/**
 * Routes the Desktop app calls. Rendered as static members of `ApiRoutes` in
 * `desktop/Okou/Core/Generated/ApiRoutes.swift`; routes with path parameters
 * become functions.
 */
export const swiftRouteBindings = [
  { swiftName: "computerUseHost", route: computerUseHostsContract.get },
  { swiftName: "nodeTunnelKeys", route: nodeTunnelContract.keys },
  { swiftName: "nodeV3Connect", route: nodeTunnelContract.connectV3 },
  {
    swiftName: "nodeV3AuthorizeStream",
    route: nodeTunnelContract.authorizeStream,
  },

  { swiftName: "nodeV3Register", route: deviceNodeContract.register },
  { swiftName: "nodeV3State", route: deviceNodeContract.state },
  { swiftName: "nodeV3RealtimeToken", route: deviceNodeContract.realtimeToken },
  { swiftName: "nodeV3Unregister", route: deviceNodeContract.unregister },
  // Keep installed Desktop routes in the compatibility inventory until
  // the supported floor excludes their callers (#58366).
  {
    swiftName: "computerUseHostRegister",
    route: computerUseSessionHostsContract.register,
  },
  {
    swiftName: "computerUseHostState",
    route: computerUseSessionHostsContract.state,
  },
  {
    swiftName: "computerUseHostV3Access",
    route: computerUseSessionHostsContract.v3Access,
  },
  {
    swiftName: "computerUseHostRealtimeToken",
    route: computerUseSessionHostsContract.realtimeToken,
  },
  {
    swiftName: "computerUseHostStop",
    route: computerUseSessionHostsContract.stop,
  },
  {
    swiftName: "computerUseHostWorkspaces",
    route: computerUseSessionHostsContract.workspaces,
  },
  {
    swiftName: "computerUseHostPersonalSkills",
    route: computerUseSessionHostsContract.syncPersonalSkills,
  },
  {
    swiftName: "computerUseHostWorkspaceSkills",
    route: computerUseSessionHostsContract.syncWorkspaceSkills,
  },
  {
    swiftName: "desktopCompatibility",
    route: desktopUpdatesContract.compatibility,
  },
  {
    swiftName: "desktopProductDmgDownload",
    route: desktopUpdatesContract.productDmgDownload,
  },
  // Retain the legacy route in the compatibility inventory until the supported
  // Desktop floor excludes builds calling POST /api/realtime/token.
  {
    swiftName: "platformRealtimeToken",
    route: platformRealtimeTokenContract.create,
  },
  {
    swiftName: "platformRealtimeJwt",
    route: platformRealtimeTokenContract.get,
  },
  { swiftName: "authMe", route: authContract.me },
  { swiftName: "org", route: orgContract.get },
  { swiftName: "orgReverification", route: orgContract.reverification },
  // Retain the legacy route in the compatibility inventory until the supported
  // Desktop floor excludes builds calling GET /api/feature-switches.
  { swiftName: "featureSwitches", route: featureSwitchesContract.get },
  {
    swiftName: "enabledFeatureSwitches",
    route: featureSwitchesContract.enabled,
  },
  {
    swiftName: "remoteDevicesDirectory",
    route: remoteDevicesContract.list,
  },
  {
    swiftName: "remoteDeviceSetAccess",
    route: remoteDevicesContract.setAccess,
  },
  {
    swiftName: "remoteDeviceSetServiceAccess",
    route: remoteDevicesContract.setServiceAccess,
  },
  {
    swiftName: "personalModelProviderUpsert",
    route: personalModelProvidersMainContract.upsert,
  },
] as const satisfies readonly SwiftRouteBinding[];
