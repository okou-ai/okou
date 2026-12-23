import {
  array,
  boolean,
  discriminatedUnion,
  enum as zEnum,
  iso,
  literal,
  number,
  object,
  string,
  union,
  uuid,
  type infer as Infer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

import {
  computerUseHostKindSchema,
  computerUseHostStatusSchema,
} from "../validators/computer-use";
import { remoteServiceSchema } from "../validators/remote-device-approval";
import { computerAccessDurationSchema } from "../validators/computer-access";

const servicePolicy = object({
  service: remoteServiceSchema,
  action: zEnum(["ask", "allow", "deny"]),
  expiresAt: iso.datetime().nullable(),
});
const accessTarget = remoteServiceSchema.or(zEnum(["all", "mac", "control"]));
const serviceChange = discriminatedUnion("action", [
  object({
    service: accessTarget,
    action: literal("allow"),
    expiresIn: computerAccessDurationSchema.or(literal("2h")),
  }).strict(),
  object({ service: accessTarget, action: literal("deny") }).strict(),
  object({ service: accessTarget, action: literal("ask") }).strict(),
  object({
    service: accessTarget,
    action: literal("approve"),
    expiresIn: computerAccessDurationSchema.optional(),
    threadId: uuid(),
  }).strict(),
]);
export type RemoteServicePolicy = Infer<typeof servicePolicy>;
export type RemoteServiceChange = Infer<typeof serviceChange>;

const access = discriminatedUnion("mode", [
  object({ mode: literal("denied") }),
  object({ mode: literal("always") }),
  object({ mode: literal("until"), expiresAt: iso.datetime() }),
  object({
    mode: literal("for"),
    hours: union([literal(1), literal(2), literal(24), literal(168)]),
  }),
]);

const device = object({
  id: uuid(),
  displayName: string(),
  accessAllowed: boolean(),
  accessExpiresAt: iso.datetime().nullable(),
});
// Old move URLs are decoded only to return the retired operation response.
const legacyMoveKind = zEnum(["desktop", "ios", "ssh", "vnc"]);
const remoteDeviceConnectionKindSchema = zEnum(["desktop"]);
const connection = object({
  supportsTerminal: boolean().optional(),
  supportsRemoteDesktop: boolean().optional(),
  id: uuid(),
  kind: remoteDeviceConnectionKindSchema,
  /** V3 host identity, independent of the connection category used for routing. */
  hostKind: computerUseHostKindSchema.optional(),
  displayName: string(),
  lastSeenAt: iso.datetime().nullable(),
  sshDependencyIds: array(uuid()),
});
export const REMOTE_SHARE_CAPABILITY = "node.team.v1";
const remoteAudience = discriminatedUnion("scope", [
  object({ scope: literal("private") }).strict(),
  object({ scope: literal("organization") }).strict(),
  object({
    scope: literal("members"),
    userIds: array(string().trim().min(1).max(128)).min(1).max(100),
  }).strict(),
]);
export type RemoteAudience = Infer<typeof remoteAudience>;
export const REMOTE_UPDATE_CAPABILITY = "node.update.v1";
const directoryDevice = device.extend({
  connections: array(connection),
  accessDurations: array(string()).optional(),
  sharing: remoteAudience.optional(),
  sharedWithMe: boolean().optional(),
  managed: literal(true).optional(),
  ownerAccess: boolean().optional(),
  supportsResources: boolean().optional(),
  supportsTunnelV3: boolean().optional(),
  unifiedAccess: boolean().optional(),
  batchAccess: boolean().optional(),
  serviceSessions: boolean().optional(),
  services: array(servicePolicy).optional(),
  software: object({
    product: zEnum(["desktop", "node"]),
    version: string(),
    supportsRemoteUpdate: boolean(),
  }).optional(),
});
// Installed directory readers decode a closed set of service names.
const wireDevice = directoryDevice.extend({
  services: array(
    servicePolicy.extend({
      service: remoteServiceSchema.exclude(["resources"]),
    }),
  ).optional(),
  resourcePolicy: servicePolicy.omit({ service: true }).optional(),
});
const inspection = object({
  status: computerUseHostStatusSchema.optional(),
  ablyLatencyMs: number().int().nonnegative().optional(),
});
const runWireDevice = wireDevice.extend(inspection.shape);
export type RemoteDeviceWireItem = Infer<typeof runWireDevice>;
const directory = object({ devices: array(wireDevice) });

// Readers ship before the API switches to the host kind (#58861). Keep the
// published route schemas unchanged until the old readers have retired.
const readConnection = connection.omit({ sshDependencyIds: true }).extend({
  kind: computerUseHostKindSchema,
});
const readDevice = wireDevice.extend({ connections: array(readConnection) });
export const remoteDirectoryReadSchema = directory.extend({
  devices: array(readDevice),
});
// Installed iOS clients decode this field. Retire the original routes once
// those clients have aged out (see #52033).
const legacyDirectory = object({
  devices: array(device.extend({ channels: array(connection) })),
});
const deviceName = string().trim().min(1).max(120);
const createDevice = object({
  id: uuid(),
  displayName: deviceName,
}).strict();
const devicePath = object({ deviceId: uuid() });
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
};
const c = initContract();
const batchRequest = object({
  actionId: uuid(),
  threadId: uuid(),
  items: string().min(1).max(8192),
  callbackPrompt: string().trim().min(1).max(400),
}).strict();
export type RemoteBatchRequest = Infer<typeof batchRequest>;

export const remoteDevicesContract = c.router({
  list: {
    method: "GET",
    path: "/api/remote-devices/directory",
    headers: authHeadersSchema,
    responses: { ...errors, 200: directory },
  },
  releases: {
    method: "GET",
    path: "/api/remote-devices/releases",
    headers: authHeadersSchema,
    responses: {
      ...errors,
      200: object({ desktop: string().nullable(), node: string().nullable() }),
    },
  },
  update: {
    method: "POST",
    path: "/api/remote-devices/:deviceId/update",
    pathParams: devicePath,
    headers: authHeadersSchema,
    body: object({ currentVersion: string().min(1).max(64) }).strict(),
    responses: {
      ...errors,
      202: c.noBody(),
      409: apiErrorSchema,
      503: apiErrorSchema,
    },
  },
  listForRun: {
    method: "GET",
    path: "/api/run/remote-devices/directory",
    query: object({ inspect: union([literal("all"), uuid()]).optional() }),
    headers: authHeadersSchema,
    responses: {
      ...errors,
      200: object({ devices: array(runWireDevice), chatThreadId: uuid() }),
    },
  },
  legacyList: {
    method: "GET",
    path: "/api/remote-devices",
    headers: authHeadersSchema,
    responses: { ...errors, 200: legacyDirectory },
  },
  create: {
    method: "POST",
    path: "/api/remote-devices",
    headers: authHeadersSchema,
    body: createDevice,
    responses: { ...errors, 200: device, 201: device },
  },
  rename: {
    method: "PATCH",
    path: "/api/remote-devices/:deviceId",
    pathParams: devicePath,
    headers: authHeadersSchema,
    body: object({ displayName: deviceName }).strict(),
    responses: { ...errors, 200: device },
  },
  // Retained for installed older iOS clients until the iOS compatibility floor
  // passes the release that removed connection moves.
  moveConnection: {
    method: "PUT",
    path: "/api/remote-devices/:deviceId/connections/:kind/:connectionId",
    pathParams: devicePath.extend({
      kind: legacyMoveKind,
      connectionId: uuid(),
    }),
    headers: authHeadersSchema,
    body: c.noBody(),
    responses: { ...errors, 204: c.noBody() },
  },
  legacyMove: {
    method: "PUT",
    path: "/api/remote-devices/:deviceId/channels/:kind/:channelId",
    pathParams: devicePath.extend({
      kind: legacyMoveKind,
      channelId: uuid(),
    }),
    headers: authHeadersSchema,
    body: c.noBody(),
    responses: { ...errors, 204: c.noBody() },
  },
  delete: {
    method: "DELETE",
    path: "/api/remote-devices/:deviceId",
    pathParams: devicePath,
    headers: authHeadersSchema,
    body: c.noBody(),
    responses: { ...errors, 204: c.noBody(), 409: apiErrorSchema },
  },
  setSharing: {
    method: "PUT",
    path: "/api/remote-devices/:deviceId/sharing",
    pathParams: devicePath,
    headers: authHeadersSchema,
    body: remoteAudience,
    responses: { ...errors, 204: c.noBody(), 503: apiErrorSchema },
  },
  requestBatch: {
    method: "POST",
    path: "/api/run/remote-devices/approval-requests",
    headers: authHeadersSchema,
    body: batchRequest,
    responses: { ...errors, 204: c.noBody() },
  },
  approveBatch: {
    method: "POST",
    path: "/api/remote-devices/batch-approval",
    headers: authHeadersSchema,
    body: batchRequest.extend({ expiresIn: computerAccessDurationSchema }),
    responses: { ...errors, 204: c.noBody(), 409: apiErrorSchema },
  },
  setServiceAccess: {
    method: "PUT",
    path: "/api/remote-devices/:deviceId/service-access",
    pathParams: devicePath,
    headers: authHeadersSchema,
    body: serviceChange,
    responses: { ...errors, 204: c.noBody(), 503: apiErrorSchema },
  },
  setAccess: {
    method: "PUT",
    path: "/api/remote-devices/:deviceId/access",
    pathParams: devicePath,
    headers: authHeadersSchema,
    body: access,
    responses: { ...errors, 200: device },
  },
  approveConnection: {
    method: "POST",
    path: "/api/chat-threads/:threadId/remote-connection-approval",
    pathParams: object({ threadId: uuid() }),
    headers: authHeadersSchema,
    body: devicePath,
    responses: { ...errors, 200: device },
  },
  approve: {
    method: "POST",
    path: "/api/chat-threads/:threadId/remote-device-approval",
    pathParams: object({ threadId: uuid() }),
    headers: authHeadersSchema,
    body: devicePath,
    responses: { ...errors, 200: device },
  },
});

export type RemoteDevice = Infer<typeof device>;
export const runRemoteDirectoryReadSchema =
  remoteDevicesContract.listForRun.responses[200].extend({
    devices: array(readDevice.extend(inspection.shape)),
  });
export type RemoteDirectoryReadItem = Infer<
  typeof runRemoteDirectoryReadSchema
>["devices"][number];
export type RemoteDeviceConnection = Omit<
  Infer<typeof readConnection>,
  "hostKind"
>;
export type RemoteDeviceConnectionKind = RemoteDeviceConnection["kind"];
export type RemoteDeviceDirectoryItem = Infer<typeof directoryDevice> &
  Infer<typeof inspection>;
export type RemoteDirectoryDevice = Omit<
  RemoteDeviceDirectoryItem,
  "connections"
> & {
  connections: RemoteDeviceConnection[];
};
export type RemoteDeviceAccess = Infer<typeof access>;
