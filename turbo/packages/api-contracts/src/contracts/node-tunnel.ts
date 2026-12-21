import {
  array,
  literal,
  union,
  number,
  record,
  object,
  string,
  url,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { loopbackChallengeSchema } from "../validators/computer-use";
import { ablyTokenRequestSchema } from "./realtime";
import { apiErrorSchema } from "./errors";

export const NODE_SERVICE_CAPABILITY = "node.service.v1";

/** Capability a Desktop/Node host advertises when it runs Okou Tunnel v3 (native iroh + QUIC). */
export const NODE_TUNNEL_V3_CAPABILITY = "node.tunnel.v3";
/** Independent presence and authenticated API pairing for V3 sessions. */
export const NODE_V3_PRESENCE = "node.v3.presence.v1";

export function supportsTunnelV3(capabilities: readonly string[]) {
  return (
    capabilities.includes(NODE_TUNNEL_V3_CAPABILITY) &&
    capabilities.includes(NODE_V3_PRESENCE)
  );
}

export function supportsV3ServiceSessions(capabilities: readonly string[]) {
  return (
    supportsTunnelV3(capabilities) &&
    capabilities.includes(NODE_SERVICE_CAPABILITY) &&
    capabilities.includes(NODE_RESOURCES_CAPABILITY)
  );
}

// Hosts and sandboxes can report the entire directory returned by the API.
export const MAX_IROH_RELAY_URLS = 16;
export const irohRelayUrlSchema = url();
const registeredRelayUrls = array(irohRelayUrlSchema)
  .max(MAX_IROH_RELAY_URLS)
  .default([]);

export const irohEndpointIdSchema = string().regex(/^[0-9a-f]{64}$/);

export const irohHostTransportSchema = object({
  endpointId: irohEndpointIdSchema,
  endpointProof: string().regex(/^[A-Za-z0-9_-]{86}$/),
  proofTimestamp: number().int().positive(),
  relayUrls: registeredRelayUrls,
  directAddrs: array(string().min(1).max(128)).max(16).default([]),
});

export const irohSandboxTransportSchema = object(irohHostTransportSchema.shape);

export const nodeTunnelV3TargetSchema = object({
  nodeId: string(),
  endpointId: irohEndpointIdSchema,
  relayUrls: array(irohRelayUrlSchema),
  /** Display region codes keyed by the authorized relay hosts for this dial. */
  relayRegions: record(string(), string()).optional(),
  /** Short-lived signed Ed25519 token (`okr1.`) for the selected relays. */
  relayToken: string().min(1).optional(),
  directAddrs: array(string().min(1)),
});

export const sandboxV3ConnectSchema = object({
  target: nodeTunnelV3TargetSchema,
});

export const nodeTunnelV3ConnectResponseSchema = object({
  bridgeNonce: uuid().optional(),
  service: zEnum(["control", "network"]),
  ticket: string().min(1),
  ticketExp: number().int().positive(),
  target: nodeTunnelV3TargetSchema,
  managed: literal(true).optional(),
  /** Chat thread of the calling run; the CLI labels activity log records with it. */
  threadId: string().optional(),
  threadTitle: string().optional(),
});

export const NODE_SCREEN_CAPABILITY = "node.screen.v2";
export const NODE_TERMINAL_CAPABILITY = "node.terminal.v1";

export const NODE_RESOURCES_CAPABILITY = "node.resources.v1";

const nodeTunnelServiceSchema = zEnum([
  "svc:resources",
  "svc:meta",
  "svc:fs",
  "svc:exec",
  "tcp",
]);

export const nodeTunnelServicesSchema = array(nodeTunnelServiceSchema)
  .min(1)
  .refine(
    (services) => {
      return new Set(services).size === services.length;
    },
    { message: "Services must be unique" },
  );

const interactiveStream = object({
  connectionId: uuid(),
  sessionId: uuid(),
  operation: zEnum(["terminal", "desktop"]),
}).strict();

const pairingKeySchema = string().regex(/^[A-Za-z0-9_-]{43}$/);

const sandboxAuthorizationSchema = object({
  ticket: string().min(1),
  ticketExp: number().int().positive(),
  nodeId: string(),
});

/** Canonical, exact targets only. A TCP wildcard is never a sandbox grant. */
const sandboxTargetSchema = union([
  literal("svc:agent:context"),
  literal("svc:agent"),
  string()
    .regex(/^tcp:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}$/)
    .refine((target) => {
      return Number(target.split(":").at(-1)) <= 65535;
    }),
]);

// The API derives the Thread, Run and assignment from the authenticated
// dispatch. Service publication stays local to the endpoint.
export const threadNodeRegistrationSchema = object({
  irohTransport: irohHostTransportSchema,
}).strict();

// A Thread dial names one exact target. It cannot carry device operations,
// a caller-selected Run, a bridge challenge or a replacement endpoint.
export const threadNodeConnectSchema = object({
  threadId: uuid(),
  target: sandboxTargetSchema.brand<"ThreadNodeTarget">(),
}).strict();

export type ThreadNodeConnectRequest = zInfer<typeof threadNodeConnectSchema>;

// Select the narrower schema from the authenticated principal, never from
// a client-provided role. A custom agent publisher cannot serve Context.
export const threadNodeBrowserConnectSchema = threadNodeConnectSchema.extend({
  target: literal("svc:agent:context"),
});

export const threadNodeConnectResponseSchema = nodeTunnelV3ConnectResponseSchema
  .pick({ ticket: true, ticketExp: true })
  .extend({
    target: nodeTunnelV3TargetSchema.extend({
      nodeId: uuid(), // Stable Thread identity
      runId: uuid(),
    }),
  });

const sandboxErrors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema,
};
const sandboxLease = object({
  runId: uuid(),
  nodeId: uuid(),
  leaseSeconds: number().int().positive(),
  keys: array(
    object({ kid: string(), publicKey: string().regex(/^[A-Za-z0-9_-]{43}$/) }),
  ),
});

const sandboxOfferSchema = sandboxLease.extend({
  leaseId: uuid(),
  subject: string().min(1),
  irohRelays: array(irohRelayUrlSchema).min(1),
  irohRelayToken: string().min(1),
});
export const threadNodeRegistrationResponseSchema = sandboxOfferSchema
  .pick({
    runId: true,
    nodeId: true,
    keys: true,
    subject: true,
    irohRelays: true,
    irohRelayToken: true,
  })
  .extend({ v3Channel: string().min(1) });

const sandboxClaimSchema = object({
  authorization: sandboxAuthorizationSchema,
  v3: sandboxV3ConnectSchema,
});

export const nodeTunnelContract = initContract().router({
  openSandboxPort: {
    method: "POST",
    path: "/api/node-tunnel/sandbox/port",
    headers: authHeadersSchema,
    body: object({
      runId: uuid(),
      port: number().int().min(1).max(65535),
    }).strict(),
    responses: {
      200: sandboxClaimSchema,
      ...sandboxErrors,
      503: apiErrorSchema,
    },
    summary: "Claim one published loopback port on another running Sandbox",
  },
  openAgentContext: {
    method: "POST",
    path: "/api/node-tunnel/sandbox/context",
    headers: authHeadersSchema,
    body: object({
      runId: uuid(),
    }).strict(),
    responses: {
      200: sandboxClaimSchema,
      ...sandboxErrors,
      426: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Claim read-only context as a browser session or the agent service as a peer Run",
  },
  offerSandbox: {
    method: "POST",
    path: "/api/node-tunnel/sandbox/offer",
    headers: authHeadersSchema,
    body: object({
      nodeId: uuid(),
      previousLeaseId: uuid().optional(),
      targets: array(sandboxTargetSchema).min(1).max(32),
      irohTransport: irohSandboxTransportSchema,
    }).strict(),
    responses: {
      200: sandboxOfferSchema,
      ...sandboxErrors,
      503: apiErrorSchema,
    },
    summary: "Register or renew a publication on the current running Sandbox",
  },
  releaseSandbox: {
    method: "POST",
    path: "/api/node-tunnel/sandbox/release",
    headers: authHeadersSchema,
    body: object({ nodeId: uuid() }).strict(),
    responses: { 200: object({ ok: literal(true) }), ...sandboxErrors },
    summary: "Stop advertising this Run's Sandbox node",
  },
  keys: {
    method: "GET",
    path: "/api/node-tunnel/keys",
    responses: {
      200: object({
        keys: array(
          object({
            kid: string().min(1),
            publicKey: string().regex(/^[A-Za-z0-9_-]{43}$/),
          }),
        ),
      }),
    },
    summary: "List the Ed25519 public keys nodes use to verify node tickets",
  },
  authorizeStream: {
    method: "POST",
    path: "/api/node-tunnel/v3/authorize-stream",
    headers: authHeadersSchema,
    body: interactiveStream,
    responses: {
      200: object({ id: uuid(), ticket: string().min(1) }),
      ...sandboxErrors,
      503: apiErrorSchema,
    },
    summary:
      "Authorize one terminal or desktop on an authenticated QUIC session",
  },
  pairStream: {
    method: "POST",
    path: "/api/node-tunnel/pair-stream",
    headers: authHeadersSchema,
    body: interactiveStream.extend({ transport: literal("iroh") }),
    responses: {
      200: object({ pairId: uuid(), pairingKey: pairingKeySchema }),
      ...sandboxErrors,
      503: apiErrorSchema,
    },
    summary:
      "Retired iOS operation. Authenticated callers receive HOST_UNSUPPORTED",
  },
  connectV3: {
    method: "POST",
    path: "/api/node-tunnel/v3/connect",
    query: object({
      service: zEnum(["control", "network"]),
      /** The already connected peer. Renew the grant without requesting dial routes. */
      renewEndpoint: irohEndpointIdSchema.optional(),
    }),
    headers: authHeadersSchema,
    body: object({
      bridge: loopbackChallengeSchema.optional(),
      connectionId: uuid(),
      services: nodeTunnelServicesSchema,
    }).strict(),
    responses: {
      200: nodeTunnelV3ConnectResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Issue an endpoint-bound Tunnel v3 ticket, target iroh relay hints, and a 24-hour relay auth token",
  },
});

export type IrohHostTransport = zInfer<typeof irohHostTransportSchema>;
export type IrohSandboxTransport = zInfer<typeof irohSandboxTransportSchema>;
export type NodeTunnelV3ConnectResponse = zInfer<
  typeof nodeTunnelV3ConnectResponseSchema
>;

export type NodeTunnelService = zInfer<typeof nodeTunnelServiceSchema>;

// Keep the installed device clients' view of connectV3 unchanged. The server
// validates both shapes and dispatches by service before issuing credentials.
const registeredEndpoint = object({
  endpointId: irohEndpointIdSchema,
}).strict();
const threadErrors = { ...sandboxErrors, 503: apiErrorSchema };
export const threadNodeContract = initContract().router({
  register: {
    method: "POST",
    path: "/api/node-tunnel/v3/register",
    headers: authHeadersSchema,
    body: threadNodeRegistrationSchema,
    responses: { 200: threadNodeRegistrationResponseSchema, ...threadErrors },
    summary: "Register the current Run's endpoint for its Thread",
  },
  unregister: {
    method: "POST",
    path: "/api/node-tunnel/v3/unregister",
    headers: authHeadersSchema,
    body: registeredEndpoint,
    responses: { 200: object({ ok: literal(true) }), ...threadErrors },
    summary: "Withdraw this Run's matching endpoint",
  },
  realtimeToken: {
    method: "POST",
    path: "/api/node-tunnel/v3/realtime-token",
    headers: authHeadersSchema,
    body: registeredEndpoint,
    responses: { 200: ablyTokenRequestSchema, ...threadErrors },
    summary: "Authenticate presence for this Run's registered endpoint",
  },
  connectV3: {
    ...nodeTunnelContract.connectV3,
    query: object({ service: literal("sandbox") }).strict(),
    body: threadNodeConnectSchema,
    responses: { 200: threadNodeConnectResponseSchema, ...threadErrors },
    summary: "Authorize one exact target on a Thread's current Run",
  },
});
