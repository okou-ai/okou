import type { ZodType } from "zod";
import { desktopChatContract } from "../contracts/desktop-chat";
import { authContract } from "../contracts/auth";
import { computerUseSessionHostsContract } from "../contracts/computer-use";
import {
  desktopUpdatesContract,
  desktopUpgradeRequiredSchema,
} from "../contracts/desktop-updates";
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
 * Bodies the Desktop app decodes or authors.
 */
export const swiftTypeBindings = [
  {
    schema: desktopChatContract.ticket.responses[200],
    swiftTypeName: "DesktopChatTicket",
    doc: ["Single-use sign-in ticket for the embedded chat window."],
  },
  {
    schema: computerUseSessionHostsContract.register.responses[200],
    swiftTypeName: "ComputerUseHostRegistration",
    doc: ["`POST /api/computer-use/hosts/register` success body."],
  },
  {
    schema: computerUseSessionHostsContract.heartbeat.responses[200],
    swiftTypeName: "ComputerUseHostHeartbeat",
    doc: ["`POST /api/computer-use/hosts/:hostId/heartbeat` success body."],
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
