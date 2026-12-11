import type { ZodType } from "zod";
import { authContract } from "../contracts/auth";
import { computerUseSessionHostsContract } from "../contracts/computer-use";
import {
  desktopUpdatesContract,
  desktopUpgradeRequiredSchema,
} from "../contracts/desktop-updates";
import { desktopShellResultSchema } from "../contracts/desktop-shell-schemas";
import { apiErrorSchema } from "../contracts/errors";
import {
  enabledFeatureSwitchesResponseSchema,
  featureSwitchesResponseSchema,
} from "../contracts/feature-switches";
import { orgResponseSchema } from "../contracts/orgs";
import { remoteDevicesContract } from "../contracts/remote-devices";

export interface SwiftTypeBinding {
  readonly schema: ZodType;
  readonly swiftTypeName: string;
  readonly doc: readonly string[];
}

/**
 * Bodies the Desktop app decodes or authors. GUI helper data and the realtime
 * token remain opaque; Shell fields are shared with the actual queue contracts.
 */
export const swiftTypeBindings = [
  {
    schema: computerUseSessionHostsContract.register.responses[200],
    swiftTypeName: "ComputerUseHostRegistration",
    doc: ["`POST /api/computer-use/hosts/register` success body."],
  },
  {
    schema: computerUseSessionHostsContract.wait.responses[200],
    swiftTypeName: "ComputerUseHostCommandWait",
    doc: [
      "Queue availability from the bounded command wait; it never claims work.",
    ],
  },
  {
    schema: computerUseSessionHostsContract.heartbeat.responses[200],
    swiftTypeName: "ComputerUseHostHeartbeat",
    doc: ["`POST /api/computer-use/hosts/:hostId/heartbeat` success body."],
  },
  {
    schema: computerUseSessionHostsContract.next.responses[200],
    swiftTypeName: "ComputerUseCommandClaim",
    doc: [
      "`POST /api/computer-use/hosts/:hostId/commands/next` success body: an",
      "idle queue or one claimed command.",
    ],
  },
  {
    schema: computerUseSessionHostsContract.workspaces.responses[200],
    swiftTypeName: "ComputerUseHostWorkspaces",
    doc: [
      "`GET /api/computer-use/hosts/:hostId/workspaces` success body listing",
      "active workspaces and the host's personal skills hash.",
    ],
  },
  {
    schema: computerUseSessionHostsContract.syncPersonalSkills.responses[200],
    swiftTypeName: "ComputerUseHostSkillsSyncResult",
    doc: [
      "Success body returned after synchronizing host personal or workspace skills.",
    ],
  },
  {
    schema: desktopShellResultSchema,
    swiftTypeName: "ComputerUseShellResult",
    doc: ["Shell result sent in the command-completion request."],
  },
  {
    schema: desktopUpgradeRequiredSchema,
    swiftTypeName: "DesktopUpgradeRequired",
    doc: ["`426` body of the Desktop-gated Computer Use routes."],
  },
  {
    schema: desktopUpdatesContract.compatibility.responses[200],
    swiftTypeName: "DesktopCompatibilityPolicy",
    doc: [
      "`GET /api/desktop/compatibility` body. A `null` floor disables enforcement.",
    ],
  },
  {
    schema: authContract.me.responses[200],
    swiftTypeName: "AuthenticatedUser",
    doc: ["`GET /api/auth/me` success body."],
  },
  {
    schema: orgResponseSchema,
    swiftTypeName: "CurrentOrganization",
    doc: ["`GET /api/org` success body."],
  },
  {
    schema: featureSwitchesResponseSchema,
    swiftTypeName: "FeatureSwitches",
    doc: ["`GET /api/feature-switches` success body."],
  },
  {
    schema: enabledFeatureSwitchesResponseSchema,
    swiftTypeName: "EnabledFeatureSwitches",
    doc: ["`GET /api/feature-switches/enabled` success body."],
  },
  {
    schema: remoteDevicesContract.list.responses[200],
    swiftTypeName: "RemoteDeviceDirectory",
    doc: ["`GET /api/remote-devices/directory` success body."],
  },
  {
    schema: remoteDevicesContract.setAccess.responses[200],
    swiftTypeName: "RemoteDevice",
    doc: ["`PUT /api/remote-devices/:deviceId/access` success body."],
  },
  {
    schema: apiErrorSchema,
    swiftTypeName: "ApiError",
    doc: ["Error envelope shared by every API error response."],
  },
] as const satisfies readonly SwiftTypeBinding[];
