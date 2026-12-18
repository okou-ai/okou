import { authContract } from "../contracts/auth";
import { computerUseSessionHostsContract } from "../contracts/computer-use";
import { desktopUpdatesContract } from "../contracts/desktop-updates";
import { featureSwitchesContract } from "../contracts/feature-switches";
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
  {
    swiftName: "computerUseHostRegister",
    route: computerUseSessionHostsContract.register,
  },
  {
    swiftName: "computerUseHostHeartbeat",
    route: computerUseSessionHostsContract.heartbeat,
  },
  {
    swiftName: "computerUseHostState",
    route: computerUseSessionHostsContract.state,
  },
  {
    swiftName: "computerUseHostRendezvous",
    route: computerUseSessionHostsContract.rendezvous,
  },
  {
    swiftName: "computerUseHostV3Access",
    route: computerUseSessionHostsContract.v3Access,
  },
  {
    swiftName: "computerUseHostV3Pair",
    route: computerUseSessionHostsContract.v3Pair,
  },
  {
    swiftName: "computerUseHostRealtimeToken",
    route: computerUseSessionHostsContract.realtimeToken,
  },
  {
    swiftName: "computerUseHostConnectionEvent",
    route: computerUseSessionHostsContract.connectionEvent,
  },
  {
    swiftName: "computerUseHostStop",
    route: computerUseSessionHostsContract.stop,
  },
  // Retain the installed 1.6.0 idle-shim route in the compatibility inventory
  // until Release 3 raises the supported Desktop floor past 1.6.0; the current
  // native runtime never polls commands/next.
  {
    swiftName: "computerUseHostCommandNext",
    route: computerUseSessionHostsContract.next,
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
