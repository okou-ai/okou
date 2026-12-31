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
}).strict();
export type RemoteDeviceRow = Infer<typeof remoteDeviceRowSchema>;

const page = object({
  userId: string(),
  orgId: string(),
  reset: boolean(),
  throughSeq: number().int().nonnegative(),
  more: boolean(),
  upserts: array(remoteDeviceRowSchema),
  deletes: array(uuid()),
});
export type RemoteDevicePage = Infer<typeof page>;

export const remoteDeviceSyncContract = initContract().router({
  read: {
    method: "GET",
    path: "/api/remote-devices/sync",
    headers: authHeadersSchema,
    query: object({ since: coerce.number().int().nonnegative().optional() }),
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
