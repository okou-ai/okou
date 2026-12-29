import { desktopUpgradeRequiredSchema } from "./desktop-updates";
import {
  array,
  boolean,
  literal,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import {
  hostWorkspaceTargetSchema,
  workspaceSkillSchema,
} from "../validators/workspaces";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import {
  irohEndpointIdSchema,
  irohHostTransportSchema,
  irohRelayUrlSchema,
} from "./node-tunnel";
import { ablyTokenRequestSchema } from "./realtime";
import {
  computerUseHostKindSchema,
  computerUseHostStatusSchema,
} from "../validators/computer-use";

export {
  computerUseHostStatusSchema,
  type ComputerUseHostKind,
} from "../validators/computer-use";

const c = initContract();

const hostNameSchema = string().trim().min(1).max(253);
const hostInstallationIdSchema = string().trim().check(uuid());
const hostVersionSchema = string().trim().min(1).max(64);
const hostOsVersionSchema = string().trim().min(1).max(128);
const authorizationRequestTokenPathParamsSchema = object({
  requestToken: string().min(1),
});
const supportedCapabilitiesSchema = array(string().trim().min(1).max(128)).max(
  50,
);

const computerUsePermissionsSchema = object({
  accessibility: boolean(),
  screenRecording: boolean(),
  automation: object({
    chrome: object({
      status: zEnum([
        "unknown",
        "granted",
        "denied",
        "not_installed",
        "not_running",
      ]),
      updatedAt: string().nullable().default(null),
      reason: string().nullable().default(null),
    }).default({ status: "unknown", updatedAt: null, reason: null }),
    safari: object({
      status: zEnum([
        "unknown",
        "granted",
        "denied",
        "not_installed",
        "not_running",
      ]),
      updatedAt: string().nullable().default(null),
      reason: string().nullable().default(null),
    }).default({ status: "unknown", updatedAt: null, reason: null }),
  }).default({
    chrome: { status: "unknown", updatedAt: null, reason: null },
    safari: { status: "unknown", updatedAt: null, reason: null },
  }),
});

const computerUseRuntimeBodySchema = object({
  installationId: hostInstallationIdSchema.optional(),
  hostKind: computerUseHostKindSchema.optional(),
  hostName: hostNameSchema,
  appVersion: hostVersionSchema,
  osVersion: hostOsVersionSchema,
  supportedCapabilities: supportedCapabilitiesSchema.default([]),
  permissions: computerUsePermissionsSchema,
  /** Signed native iroh transport and local bridge metadata for Tunnel v3. */
  irohTransport: irohHostTransportSchema
    .extend({
      // Older APIs strip this opt-in and return a generation-only registration.
      endpointRegistration: boolean().optional(),
    })
    .nullable()
    .optional(),
});

const computerUseHostStartBodySchema = computerUseRuntimeBodySchema.extend({
  installationId: hostInstallationIdSchema,
});

export const computerUseHostSchema = object({
  id: string(),
  hostName: string().optional(),
  displayName: string(),
  appVersion: string(),
  osVersion: string(),
  supportedCapabilities: array(string()),
  permissions: computerUsePermissionsSchema,
  status: computerUseHostStatusSchema,
  ablyLatencyMs: number().int().nonnegative().optional(),
  lastSeenAt: string(),
  createdAt: string(),
});

const computerUseHostStateResponseSchema = object({
  ok: literal(true),
  hostId: string(),
  /** Server-configured Okou iroh-relay URLs (RelayMap) for Tunnel v3. */
  irohRelays: array(irohRelayUrlSchema).optional(),
  /** Short-lived signed Ed25519 relay auth token (`okr1.`) for Tunnel v3. */
  irohRelayToken: string().min(1).optional(),
});

export const computerUseHostStopResponseSchema = object({
  ok: literal(true),
  hostId: string(),
});

export const computerUseHostListResponseSchema = object({
  hosts: array(computerUseHostSchema),
});

export const computerUseAuthorizationSourceSchema = zEnum([
  "chat",
  "slack",
  "teams",
]);

export const computerUseAuthorizationRequestResponseSchema = object({
  id: uuid(),
  source: computerUseAuthorizationSourceSchema,
  chatThreadId: uuid().nullable(),
  expiresAt: string(),
  completedAt: string().nullable(),
  computerUseHostId: uuid().nullable(),
  hosts: array(computerUseHostSchema),
});

const computerUseAuthorizationRequestApplyBodySchema = object({
  computerUseHostId: uuid(),
});

export const computerUseAuthorizationRequestApplyResponseSchema = object({
  ok: literal(true),
  source: computerUseAuthorizationSourceSchema,
  computerUseHostId: uuid(),
});

const hostPathParamsSchema = object({ hostId: uuid() });

export const computerUseHostsContract = c.router({
  /**
   * Inventory only. `status` reflects registration state and never waits on a
   * presence provider; read `get` for one host's live presence.
   */
  list: {
    method: "GET",
    path: "/api/computer-use/hosts",
    headers: authHeadersSchema,
    responses: {
      503: apiErrorSchema,
      200: computerUseHostListResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "List linked desktop computer-use hosts",
  },
  get: {
    method: "GET",
    path: "/api/computer-use/hosts/:hostId",
    headers: authHeadersSchema,
    pathParams: hostPathParamsSchema,
    responses: {
      503: apiErrorSchema,
      200: computerUseHostSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Read one linked computer-use host with live presence",
  },
});

export const computerUseAuthorizationRequestsContract = c.router({
  get: {
    method: "GET",
    path: "/api/computer-use/authorization-requests/:requestToken",
    headers: authHeadersSchema,
    pathParams: authorizationRequestTokenPathParamsSchema,
    responses: {
      503: apiErrorSchema,
      200: computerUseAuthorizationRequestResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      410: apiErrorSchema,
    },
    summary: "Read a Computer Use authorization request",
  },
  apply: {
    method: "POST",
    path: "/api/computer-use/authorization-requests/:requestToken/apply",
    headers: authHeadersSchema,
    pathParams: authorizationRequestTokenPathParamsSchema,
    body: computerUseAuthorizationRequestApplyBodySchema,
    responses: {
      503: apiErrorSchema,
      200: computerUseAuthorizationRequestApplyResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      410: apiErrorSchema,
    },
    summary: "Bind a Computer Use host for a delegated authorization request",
  },
});

export type ComputerUseHost = zInfer<typeof computerUseHostSchema>;
export type ComputerUseHostListResponse = zInfer<
  typeof computerUseHostListResponseSchema
>;
export type ComputerUseAuthorizationRequestResponse = zInfer<
  typeof computerUseAuthorizationRequestResponseSchema
>;
export type ComputerUseAuthorizationRequestApplyResponse = zInfer<
  typeof computerUseAuthorizationRequestApplyResponseSchema
>;
export type ComputerUseAuthorizationSource = zInfer<
  typeof computerUseAuthorizationSourceSchema
>;
export type ComputerUseAuthorizationRequestsContract =
  typeof computerUseAuthorizationRequestsContract;
export type ComputerUseHostsContract = typeof computerUseHostsContract;

// Installed hosts send a generation until all three native floors require endpoint-aware builds.
const sessionHostPathParamsSchema = object({ hostId: uuid() });
const hostRegistrationSchema = object({
  endpointId: irohEndpointIdSchema.optional(),
  connectionGeneration: number().int().positive().optional(),
});
const sessionHostResponses = {
  401: apiErrorSchema,
  403: apiErrorSchema,
  409: apiErrorSchema,
  429: apiErrorSchema,
  503: apiErrorSchema,
};

const deviceRegistrationSchema = hostRegistrationSchema
  .extend(sessionHostPathParamsSchema.shape)
  .strict();

export const deviceNodeContract = c.router({
  register: {
    method: "POST",
    path: "/api/node-tunnel/v3/register",
    headers: authHeadersSchema,
    body: computerUseHostStartBodySchema.strict(),
    responses: {
      200: hostRegistrationSchema.extend({
        connectionGeneration: number().int().positive(),
        hostId: uuid(),
        // Required by the published Desktop registration contract.
        rendezvous: literal(false),
        v3Channel: string().min(1),
        /** Server-configured Okou iroh-relay URLs (RelayMap) for Tunnel v3. */
        irohRelays: array(irohRelayUrlSchema).optional(),
        /** Short-lived signed Ed25519 relay auth token (`okr1.`) for Tunnel v3. */
        irohRelayToken: string().min(1).optional(),
      }),
      426: desktopUpgradeRequiredSchema,
      ...sessionHostResponses,
    },
    summary: "Register a device host",
  },
  state: {
    method: "POST",
    path: "/api/node-tunnel/v3/state",
    headers: authHeadersSchema,
    body: computerUseRuntimeBodySchema
      .extend(deviceRegistrationSchema.shape)
      .strict(),
    responses: {
      200: computerUseHostStateResponseSchema,
      426: desktopUpgradeRequiredSchema,
      ...sessionHostResponses,
    },
    summary: "Synchronize changed computer-use host state",
  },
  realtimeToken: {
    method: "POST",
    path: "/api/node-tunnel/v3/realtime-token",
    headers: authHeadersSchema,
    body: deviceRegistrationSchema,
    responses: { 200: ablyTokenRequestSchema, ...sessionHostResponses },
    summary: "Issue realtime credentials for this authorized host registration",
  },
  unregister: {
    method: "POST",
    path: "/api/node-tunnel/v3/unregister",
    headers: authHeadersSchema,
    body: deviceRegistrationSchema,
    responses: {
      200: computerUseHostStopResponseSchema,
      ...sessionHostResponses,
    },
    summary: "Withdraw the current device connection",
  },
});

export const computerUseSessionHostsContract = c.router({
  enroll: {
    method: "POST",
    path: "/api/computer-use/hosts/enroll",
    headers: authHeadersSchema,
    body: computerUseHostStartBodySchema,
    responses: {
      200: object({
        hostId: uuid(),
        hostCredential: string().min(1),
      }),
      426: desktopUpgradeRequiredSchema,
      ...sessionHostResponses,
    },
    summary:
      "Enroll a node host using Clerk OAuth and issue a per-host credential",
  },
  // Installed device clients pass the connection ID in the :hostId path segment.
  register: {
    ...deviceNodeContract.register,
    path: "/api/computer-use/hosts/register",
    body: computerUseHostStartBodySchema,
  },
  state: {
    ...deviceNodeContract.state,
    path: "/api/computer-use/hosts/:hostId/state",
    pathParams: sessionHostPathParamsSchema,
    body: computerUseRuntimeBodySchema.extend(hostRegistrationSchema.shape),
  },
  v3Access: {
    method: "POST",
    path: "/api/computer-use/hosts/:hostId/v3-access",
    headers: authHeadersSchema,
    pathParams: sessionHostPathParamsSchema,
    body: hostRegistrationSchema.extend({ catalog: boolean().optional() }),
    responses: {
      200: object({
        catalog: object({ url: string(), key: string() }).optional(),
        control: number().int(),
        network: number().int(),
        generation: number().int().positive(),
        endpointId: irohEndpointIdSchema.optional(),
        members: array(
          object({
            memberId: uuid(),
            control: number().int(),
            network: number().int(),
          }),
        ).optional(),
      }),
      ...sessionHostResponses,
    },
    summary: "Read current revocation versions for this host registration",
  },
  realtimeToken: {
    ...deviceNodeContract.realtimeToken,
    path: "/api/computer-use/hosts/:hostId/realtime-token",
    pathParams: sessionHostPathParamsSchema,
    body: hostRegistrationSchema,
  },
  stop: {
    ...deviceNodeContract.unregister,
    path: "/api/computer-use/hosts/:hostId/stop",
    pathParams: sessionHostPathParamsSchema,
    body: hostRegistrationSchema,
  },
  revoke: {
    method: "POST",
    path: "/api/computer-use/hosts/:hostId/revoke",
    headers: authHeadersSchema,
    pathParams: sessionHostPathParamsSchema,
    body: object({}),
    responses: {
      200: computerUseHostStopResponseSchema,
      ...sessionHostResponses,
    },
    summary: "Revoke a node host credential and take the host offline",
  },
  workspaces: {
    method: "GET",
    path: "/api/computer-use/hosts/:hostId/workspaces",
    headers: authHeadersSchema,
    pathParams: sessionHostPathParamsSchema,
    responses: {
      200: object({
        personalSkillsHash: string().nullable(),
        workspaces: array(hostWorkspaceTargetSchema),
      }),
      404: apiErrorSchema,
      ...sessionHostResponses,
    },
    summary: "List active workspaces assigned to this computer-use host",
  },
  syncPersonalSkills: {
    method: "PUT",
    path: "/api/computer-use/hosts/:hostId/personal-skills",
    headers: authHeadersSchema,
    pathParams: sessionHostPathParamsSchema,
    body: hostRegistrationSchema.extend({
      skillsHash: string().min(1).max(128),
      skills: array(workspaceSkillSchema).max(500),
    }),
    responses: {
      200: object({
        changed: boolean(),
        revision: number().int().nonnegative(),
      }),
      400: apiErrorSchema,
      404: apiErrorSchema,
      ...sessionHostResponses,
    },
    summary: "Synchronize host-level personal skills discovered on Desktop",
  },
  syncWorkspaceSkills: {
    method: "PUT",
    path: "/api/computer-use/hosts/:hostId/workspaces/:workspaceId/skills",
    headers: authHeadersSchema,
    pathParams: sessionHostPathParamsSchema.extend({
      workspaceId: uuid(),
    }),
    body: hostRegistrationSchema.extend({
      skillsHash: string().min(1).max(128),
      skills: array(workspaceSkillSchema).max(500),
    }),
    responses: {
      200: object({
        changed: boolean(),
        revision: number().int().nonnegative(),
      }),
      400: apiErrorSchema,
      404: apiErrorSchema,
      ...sessionHostResponses,
    },
    summary: "Synchronize workspace-scoped skills discovered on Desktop",
  },
});
