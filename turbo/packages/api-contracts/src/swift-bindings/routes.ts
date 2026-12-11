import { authContract } from "../contracts/auth";
import { computerUseSessionHostsContract } from "../contracts/computer-use";
import { desktopUpdatesContract } from "../contracts/desktop-updates";
import { featureSwitchesContract } from "../contracts/feature-switches";
import { orgContract } from "../contracts/org-routes";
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
  // Retain the installed 0.56.1 route in the compatibility inventory until the
  // supported Desktop floor excludes it; the current native runtime never waits.
  {
    swiftName: "computerUseHostCommandWait",
    route: computerUseSessionHostsContract.wait,
  },
  {
    swiftName: "computerUseHostState",
    route: computerUseSessionHostsContract.state,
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
  {
    swiftName: "computerUseHostCommandNext",
    route: computerUseSessionHostsContract.next,
  },
  {
    swiftName: "computerUseHostCommandComplete",
    route: computerUseSessionHostsContract.complete,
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
] as const satisfies readonly SwiftRouteBinding[];
