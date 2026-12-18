import { boolean, object, type ZodType } from "zod";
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
import { modelProviderResponseSchema } from "../contracts/model-providers";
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
    // Project only the fields the rendezvous client consumes. Installed
    // clients still need the complete registration and state responses.
    schema: computerUseSessionHostsContract.register.responses[200]
      .pick({
        connectionGeneration: true,
        hostId: true,
        v3Channel: true,
        irohRelays: true,
        irohRelayToken: true,
      })
      .extend({
        rendezvous:
          computerUseSessionHostsContract.register.responses[200].shape.rendezvous.unwrap(),
      }),
    swiftTypeName: "ComputerUseHostRegistration",
    doc: ["`POST /api/computer-use/hosts/register` success body."],
  },
  {
    schema: computerUseSessionHostsContract.state.responses[200].pick({
      ok: true,
      hostId: true,
      irohRelays: true,
      irohRelayToken: true,
    }),
    swiftTypeName: "ComputerUseHostState",
    doc: ["`POST /api/computer-use/hosts/:hostId/state` success body."],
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
    schema: remoteDevicesContract.setAccess.responses[200],
    swiftTypeName: "RemoteDevice",
    doc: ["`PUT /api/remote-devices/:deviceId/access` success body."],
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
