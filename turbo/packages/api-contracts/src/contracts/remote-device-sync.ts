import {
  array,
  boolean,
  coerce,
  number,
  object,
  string,
  uuid,
  type infer as Infer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { remoteAudienceSchema, remoteDevicesContract } from "./remote-devices";
import { apiErrorSchema } from "./errors";
import { computerUseHostKindSchema } from "../validators/computer-use";

// Advertised features describe installed software. They never grant access.
export const remoteDeviceRowSchema = object({
  id: uuid(),
  displayName: string(),
  hostKind: computerUseHostKindSchema,
  appVersion: string(),
  osVersion: string(),
  supportedCapabilities: array(string()),
  hasLocalAgentSession: boolean().optional(),
  sharing: remoteAudienceSchema.optional(),
}).strict();
export type RemoteDeviceRow = Infer<typeof remoteDeviceRowSchema>;

// Connection, sharing and grant fields are valid only for this read. Personal
// titles (including connection titles) come exclusively from the checkpoint.
const device = remoteDevicesContract.list.responses[200].shape.devices.element;
const live = object({
  owned: array(
    device.omit({ displayName: true, sharedWithMe: true }).extend({
      connections: array(
        device.shape.connections.element.omit({ displayName: true }),
      ),
    }),
  ),
  shared: array(device),
});

const page = object({
  userId: string(),
  orgId: string(),
  reset: boolean(),
  throughSeq: number().int().nonnegative(),
  more: boolean(),
  upserts: array(remoteDeviceRowSchema),
  deletes: array(uuid()),
  live: live.optional(),
});
export type RemoteDevicePage = Infer<typeof page>;

export const remoteDeviceSyncContract = initContract().router({
  read: {
    method: "GET",
    path: "/api/remote-devices/sync",
    headers: authHeadersSchema,
    query: object({
      since: coerce.number().int().nonnegative().optional(),
      live: string()
        .regex(/^(1|owned)$/)
        .optional(),
    }),
    responses: {
      200: page,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Read the member's own devices or a contiguous page of directory changes",
  },
});
