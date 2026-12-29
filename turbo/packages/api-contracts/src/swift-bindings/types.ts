import { boolean, object, type ZodType } from "zod";
import { authContract } from "../contracts/auth";
import {
  computerUseHostsContract,
  computerUseSessionHostsContract,
  deviceNodeContract,
} from "../contracts/computer-use";
import {
  desktopUpdatesContract,
  desktopUpgradeRequiredSchema,
} from "../contracts/desktop-updates";
import { apiErrorSchema } from "../contracts/errors";
import {
  enabledFeatureSwitchesResponseSchema,
  featureSwitchesResponseSchema,
} from "../contracts/feature-switches";
import { modelProviderResponseSchema } from "../contracts/model-providers";
import { nodeTunnelContract } from "../contracts/node-tunnel";
import { orgContract } from "../contracts/org-routes";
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
    schema: computerUseHostsContract.get.responses[200].pick({
      id: true,
      osVersion: true,
      status: true,
      lastSeenAt: true,
    }),
    swiftTypeName: "ComputerPresence",
    doc: ["Live presence for one owned computer."],
  },
  {
    schema: nodeTunnelContract.connectV3.responses[200].pick({
      service: true,
      ticket: true,
      target: true,
    }),
    swiftTypeName: "ComputerOffer",
    doc: ["Connection ticket and authenticated target for a viewer."],
  },
  {
    schema: nodeTunnelContract.authorizeStream.responses[200],
    swiftTypeName: "ComputerStreamGrant",
    doc: ["Single-use authorization for an interactive stream."],
  },

  {
    schema: deviceNodeContract.register.responses[200]
      .pick({
        connectionGeneration: true,
        endpointId: true,
        hostId: true,
        v3Channel: true,
        irohRelays: true,
        irohRelayToken: true,
      })
      .partial({ connectionGeneration: true }),
    swiftTypeName: "ComputerUseHostRegistration",
    doc: ["`POST /api/node-tunnel/v3/register` success body."],
  },
  {
    schema: deviceNodeContract.state.responses[200].pick({
      ok: true,
      hostId: true,
      irohRelays: true,
      irohRelayToken: true,
    }),
    swiftTypeName: "ComputerUseHostState",
    doc: ["`POST /api/node-tunnel/v3/state` success body."],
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
    schema: orgContract.reverification.responses[200],
    swiftTypeName: "OrganizationReverification",
    doc: ["`GET /api/org/reverification` success body."],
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
    schema: object({
      provider: modelProviderResponseSchema.pick({
        id: true,
        type: true,
        accountEmail: true,
        planType: true,
      }),
      created: boolean(),
    }),
    swiftTypeName: "PersonalModelProviderUpsertResult",
    doc: ["`POST /api/me/model-providers` success body."],
  },
  {
    schema: apiErrorSchema,
    swiftTypeName: "ApiError",
    doc: ["Error envelope shared by every API error response."],
  },
] as const satisfies readonly SwiftTypeBinding[];
