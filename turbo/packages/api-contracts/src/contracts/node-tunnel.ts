import { deviceRequest } from "../validators/device-id";
import {
  array,
  boolean,
  literal,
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
import {
  loopbackChallengeSchema,
  type ComputerUseHostKind,
} from "../validators/computer-use";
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

export function supportsV3ServiceSessions(
  capabilities: readonly string[],
  hostKind: ComputerUseHostKind,
) {
  return (
    supportsTunnelV3(capabilities) &&
    capabilities.includes(NODE_SERVICE_CAPABILITY) &&
    (hostKind === "android" || capabilities.includes(NODE_RESOURCES_CAPABILITY))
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
export const NODE_AGENT_CATALOG = "node.agent.catalog.v1";
export const NODE_AGENT_CAPABILITY = "node.agent.v1";
export const NODE_AGENT_PTY_CAPABILITY = "node.agent-pty.v1";
export const NODE_TERMINAL_CAPABILITY = "node.terminal.v1";

export const NODE_RESOURCES_CAPABILITY = "node.resources.v1";

/** Advertised only by the bundled node supervised by Okou Desktop on macOS. */
export const NODE_CHROME_CAPABILITY = "node.chrome.v2";

const nodeTunnelServiceSchema = zEnum([
  "svc:resources",
  "svc:meta",
  "svc:fs",
  // Accept older mixed Control requests until old CLI sandboxes drain and
  // the App version floor excludes builds that still send this service.
  // Remove with stripRetiredServices in agency-deployment-compatibility-cleanup.
  "svc:local-agent",
  "svc:exec",
  "svc:chrome",
  "svc:chrome-profiles",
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
  deviceId: uuid(),
  sessionId: uuid(),
  operation: zEnum(["terminal", "desktop", "agent"]),
}).strict();

const pairingKeySchema = string().regex(/^[A-Za-z0-9_-]{43}$/);

// The API derives the Thread, Run and assignment from the authenticated
// dispatch. Service publication stays local to the endpoint.
export const threadNodeRegistrationSchema = object({
  irohTransport: irohHostTransportSchema.extend({
    /** Sandbox telemetry only. Null means no advertised home was connected. */
    relayStatus: object({
      connectedIndex: number()
        .int()
        .min(0)
        .max(MAX_IROH_RELAY_URLS - 1)
        .nullable(),
    }).optional(),
  }),
}).strict();

export type ThreadNodeTransport = zInfer<
  typeof threadNodeRegistrationSchema
>["irohTransport"];

// A Thread dial names one service. It cannot carry device operations,
// a caller-selected Run, a bridge challenge or a replacement endpoint.
export const threadNodeConnectSchema = object({
  threadId: uuid(),
  target: zEnum([
    "svc:agent:context",
    "svc:agent",
    "svc:network",
    "svc:fs",
    "svc:exec",
  ]),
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
      /** Whether this browser grant required publishing a sandbox wake. */
      relayWakeRequested: boolean().optional(),
      /** Browser Context grants include the signed generation for rediscovery. */
      publicationEpoch: string()
        .regex(/^[0-9a-f]{32}$/)
        .optional(),
    }),
  });

const tunnelErrors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
};
export const threadNodeRegistrationResponseSchema = object({
  runId: uuid(),
  nodeId: uuid(),
  keys: array(
    object({ kid: string(), publicKey: string().regex(/^[A-Za-z0-9_-]{43}$/) }),
  ),
  v3Channel: string().min(1),
  /** This API wakes the registered Run over its private channel on first dial. */
  relayOnDemand: literal(true),
  subject: string().min(1),
  irohRelays: array(irohRelayUrlSchema).min(1),
  irohRelayToken: string().min(1),
});
export const nodeTunnelContract = initContract().router({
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
    body: deviceRequest(interactiveStream),
    responses: {
      200: object({ id: uuid(), ticket: string().min(1) }),
      ...tunnelErrors,
      409: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Authorize one terminal, agent or desktop on an authenticated QUIC session",
  },
  pairStream: {
    method: "POST",
    path: "/api/node-tunnel/pair-stream",
    headers: authHeadersSchema,
    body: deviceRequest(
      interactiveStream.extend({ transport: literal("iroh") }),
    ),
    responses: {
      200: object({ pairId: uuid(), pairingKey: pairingKeySchema }),
      ...tunnelErrors,
      409: apiErrorSchema,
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
    body: deviceRequest(
      object({
        bridge: loopbackChallengeSchema.optional(),
        deviceId: uuid(),
        services: nodeTunnelServicesSchema,
      }).strict(),
    ),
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
export type NodeTunnelV3ConnectResponse = zInfer<
  typeof nodeTunnelV3ConnectResponseSchema
>;

export type NodeTunnelService = zInfer<typeof nodeTunnelServiceSchema>;

// Keep the installed device clients' view of connectV3 unchanged. The server
// validates both shapes and dispatches by service before issuing credentials.
const registeredEndpoint = object({
  endpointId: irohEndpointIdSchema,
}).strict();
const threadErrors = { ...tunnelErrors, 503: apiErrorSchema };
export const threadNodeContract = initContract().router({
  register: {
    method: "POST",
    path: "/api/node-tunnel/v3/register",
    headers: authHeadersSchema,
    body: threadNodeRegistrationSchema,
    responses: { 200: threadNodeRegistrationResponseSchema, ...threadErrors },
    summary: "Register the current Run's endpoint for its Thread",
  },
  state: {
    method: "POST",
    path: "/api/node-tunnel/v3/state",
    headers: authHeadersSchema,
    body: threadNodeRegistrationSchema,
    responses: { 200: threadNodeRegistrationResponseSchema, ...threadErrors },
    summary: "Refresh this Run's registered endpoint and relay credentials",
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
    summary: "Authorize one service on a Thread's current Run",
  },
});
