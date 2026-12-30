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
import { MAX_COMPUTER_UPDATES } from "../validators/computer-version";
import { computerAccessDurationSchema } from "../validators/computer-access";

export const REMOTE_AGENT_TOKEN_PREFIX = "vm0_remote_agent_";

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
const connection = object({
  supportsTerminal: boolean().optional(),
  supportsAgent: boolean().optional(),
  supportsAgentCatalog: boolean().optional(),
  supportsBrowser: boolean().optional(),
  supportsRemoteDesktop: boolean().optional(),
  id: uuid(),
  kind: computerUseHostKindSchema,
  displayName: string(),
  lastSeenAt: iso.datetime().nullable(),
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
  // The viewing member's latest successful terminal or desktop grant.
  lastAccessedAt: iso.datetime().optional(),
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
const agentWireDevice = wireDevice
  .omit({ lastAccessedAt: true })
  .extend(inspection.shape);
export type RemoteDeviceWireItem = Infer<typeof wireDevice> &
  Infer<typeof inspection>;
const directory = object({ devices: array(wireDevice) });

const deviceName = string().trim().min(1).max(120);
const devicePath = object({ deviceId: uuid() });
const updateVersion = string().min(1).max(64);
const updateTarget = devicePath
  .extend({ currentVersion: updateVersion })
  .strict();
export type ComputerUpdateTarget = Infer<typeof updateTarget>;
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
};
const c = initContract();
const approvalId = object({ actionId: uuid() });
const accessRequest = approvalId
  .extend({
    items: string().min(1).max(8192),
  })
  .strict();
const batchRequest = object({
  actionId: uuid(),
  threadId: uuid(),
  items: string().min(1).max(8192),
  callbackPrompt: string().trim().min(1).max(400),
}).strict();
export type RemoteBatchRequest =
  Infer<typeof batchRequest> | Infer<typeof accessRequest>;

export const remoteDevicesContract = c.router({
  list: {
    method: "GET",
    path: "/api/remote-devices/directory",
    headers: authHeadersSchema,
    responses: { ...errors, 200: directory },
  },
  agentCatalog: {
    method: "POST",
    path: "/api/remote-devices/agent-catalog/subscriptions",
    headers: authHeadersSchema,
    body: object({ connections: array(uuid()).min(1).max(128) }).strict(),
    responses: {
      ...errors,
      200: object({ url: string(), key: uuid(), connections: array(uuid()) }),
      503: apiErrorSchema,
    },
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
    body: object({ currentVersion: updateVersion }).strict(),
    responses: {
      ...errors,
      202: c.noBody(),
      409: apiErrorSchema,
      503: apiErrorSchema,
    },
  },
  updateMany: {
    method: "POST",
    path: "/api/remote-devices/updates",
    headers: authHeadersSchema,
    body: object({
      devices: array(updateTarget).min(1).max(MAX_COMPUTER_UPDATES),
    }).strict(),
    responses: {
      ...errors,
      200: object({ sent: array(uuid()) }),
    },
  },
  listForAgent: {
    method: "GET",
    path: "/api/remote-devices/agent-directory",
    query: object({ inspect: union([literal("all"), uuid()]).optional() }),
    headers: authHeadersSchema,
    responses: { ...errors, 200: object({ devices: array(agentWireDevice) }) },
  },
  listForRun: {
    method: "GET",
    path: "/api/run/remote-devices/directory",
    query: object({ inspect: union([literal("all"), uuid()]).optional() }),
    headers: authHeadersSchema,
    responses: {
      ...errors,
      200: object({ devices: array(agentWireDevice), chatThreadId: uuid() }),
    },
  },
  rename: {
    method: "PATCH",
    path: "/api/remote-devices/:deviceId",
    pathParams: devicePath,
    headers: authHeadersSchema,
    body: object({ displayName: deviceName }).strict(),
    responses: { ...errors, 200: device },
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
  createAgentSession: {
    method: "POST",
    path: "/api/remote-devices/agent-sessions",
    headers: authHeadersSchema,
    body: object({ connect: boolean() }).strict(),
    responses: {
      ...errors,
      200: object({ token: string(), expiresAt: number().int() }),
    },
  },
  requestAccess: {
    method: "POST",
    path: "/api/remote-devices/approval-requests",
    headers: authHeadersSchema,
    body: accessRequest,
    responses: { ...errors, 204: c.noBody() },
  },
  accessRequest: {
    method: "GET",
    path: "/api/remote-devices/approval-requests/:actionId",
    pathParams: approvalId,
    headers: authHeadersSchema,
    responses: {
      ...errors,
      200: accessRequest.extend({
        status: zEnum(["pending", "approved", "denied"]),
      }),
    },
  },
  decideAccess: {
    method: "POST",
    path: "/api/remote-devices/approval-requests/:actionId",
    pathParams: approvalId,
    headers: authHeadersSchema,
    body: discriminatedUnion("action", [
      object({
        action: literal("approve"),
        expiresIn: computerAccessDurationSchema,
      }).strict(),
      object({ action: literal("deny") }).strict(),
    ]),
    responses: { ...errors, 204: c.noBody(), 409: apiErrorSchema },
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
});

export type RemoteDevice = Infer<typeof device>;
export type RemoteDeviceConnection = Infer<typeof connection>;
export type RemoteDeviceConnectionKind = RemoteDeviceConnection["kind"];
export type RemoteDirectoryDevice = Infer<typeof directoryDevice> &
  Infer<typeof inspection>;
export type RemoteDeviceAccess = Infer<typeof access>;
