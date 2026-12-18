import {
  activityCursorSchema,
  runActivitySchema,
} from "../validators/run-diagnostics";
import {
  array,
  boolean,
  literal,
  union,
  undefined as zUndefined,
  number,
  object,
  string,
  url,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

export const NODE_SERVICE_CAPABILITY = "node.service.v1";

// Keep target-specific v2 for hosts without the full capability set. Retire
// that path after host adoption, Web/client floors, runner drain and removal
// of old serving and rollback API targets (Release 2).
export function supportsServiceSessions(capabilities: readonly string[] = []) {
  return (
    capabilities.includes(NODE_TUNNEL_CAPABILITY) &&
    capabilities.includes(NODE_SERVICE_CAPABILITY) &&
    capabilities.includes(NODE_RENDEZVOUS_CAPABILITY) &&
    capabilities.includes(NODE_RESOURCES_CAPABILITY)
  );
}

/** Capability a Desktop/Node host advertises when it runs the resident node tunnel. */
export const NODE_TUNNEL_CAPABILITY = "node.tunnel.v2";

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

/** Keep a V3-only registration isolated across subsequent state publications. */
export function v3HostCapabilities(capabilities: readonly string[]) {
  const pipeCapabilities = new Set([
    NODE_TUNNEL_CAPABILITY,
    NODE_RENDEZVOUS_CAPABILITY,
    NODE_DELEGATE_CAPABILITY,
    NODE_WEBRTC_CAPABILITY,
    NODE_TRICKLE_CAPABILITY,
    NODE_MANAGED_RTC_CAPABILITY,
  ]);
  return capabilities.filter((name) => {
    return !pipeCapabilities.has(name);
  });
}

export function supportsV3ServiceSessions(capabilities: readonly string[]) {
  return (
    supportsTunnelV3(capabilities) &&
    capabilities.includes(NODE_SERVICE_CAPABILITY) &&
    capabilities.includes(NODE_RESOURCES_CAPABILITY)
  );
}

export const irohRelayUrlSchema = url();

export const irohEndpointIdSchema = string().regex(/^[0-9a-f]{64}$/);

export const irohHostTransportSchema = object({
  endpointId: irohEndpointIdSchema,
  endpointProof: string().regex(/^[A-Za-z0-9_-]{86}$/),
  proofTimestamp: number().int().positive(),
  relayUrls: array(irohRelayUrlSchema).max(8).default([]),
  directAddrs: array(string().min(1).max(128)).max(16).default([]),
});

export const irohSandboxTransportSchema = object({
  endpointId: irohEndpointIdSchema,
  endpointProof: string().regex(/^[A-Za-z0-9_-]{86}$/),
  proofTimestamp: number().int().positive(),
  relayUrls: array(irohRelayUrlSchema).max(8).default([]),
  directAddrs: array(string().min(1).max(128)).max(16).default([]),
});

export const nodeTunnelV3TargetSchema = object({
  nodeId: string(),
  endpointId: irohEndpointIdSchema,
  relayUrls: array(irohRelayUrlSchema),
  /** Short-lived signed Ed25519 token (`okr1.`) for authenticating to `*.relay.okou.site`. */
  relayToken: string().min(1).optional(),
  directAddrs: array(string().min(1)),
});

export const sandboxV3ConnectSchema = object({
  target: nodeTunnelV3TargetSchema,
});

export const nodeTunnelV3ConnectResponseSchema = object({
  service: zEnum(["control", "network"]).optional(),
  ticket: string().min(1),
  ticketExp: number().int().positive(),
  target: nodeTunnelV3TargetSchema,
  managed: literal(true).optional(),
  /** Chat thread of the calling run; the CLI labels activity log records with it. */
  threadId: string().optional(),
  threadTitle: string().optional(),
});

export const NODE_DELEGATE_CAPABILITY = "node.delegate.v1";
export const NODE_SCREEN_CAPABILITY = "node.screen.v2";
export const NODE_TERMINAL_CAPABILITY = "node.terminal.v1";
export const NODE_MANAGED_RTC_CAPABILITY = "node.webrtc.managed.v1";
export const NODE_RENDEZVOUS_CAPABILITY = "node.rendezvous.v1";
export const NODE_TRICKLE_CAPABILITY = "node.webrtc.trickle.v1";
export const NODE_WEBRTC_CAPABILITY = "node.webrtc.v1";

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

const pipeTokenSchema = string().regex(/^[A-Za-z0-9_-]{43}$/);

const nodeTunnelTicketSchema = object({
  service: zEnum(["control", "network"]).optional(),
  ticket: string().min(1),
  ticketExp: number().int().positive(),
  nodeId: string(),
  /** Older clients require this key. Older servers may still return a port. */
  localPort: number().int().min(1).max(65_535).nullable(),
  managed: literal(true).optional(),
  /** Chat thread of the calling run; the CLI labels activity log records with it. */
  threadId: string().optional(),
  threadTitle: string().optional(),
});

const nodeTunnelPipeGrantSchema = object({
  mode: literal("tunnel"),
  pipeId: pipeTokenSchema,
  sub: string().regex(/^[A-Za-z0-9_-]{1,128}:[A-Za-z0-9_-]{1,128}$/),
  port: number().int().min(1).max(65_535),
  exp: number().int().positive(),
  clientSig: pipeTokenSchema,
  rtcSocket: string().min(1).optional(),
  directOnly: literal(true).optional(),
  webRtcToken: string().min(1).optional(),
  rtcChannels: object({
    offer: string().min(1),
    answer: string().min(1),
  }).optional(),
  relayUrl: string().min(1),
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

const sandboxOfferSchema = union([
  sandboxLease.extend({
    leaseId: uuid(),
    subject: string().min(1),
    irohRelays: array(irohRelayUrlSchema).min(1),
    irohRelayToken: string().min(1),
    grant: zUndefined().optional(),
  }),
  sandboxLease.extend({
    grant: nodeTunnelPipeGrantSchema
      .omit({ clientSig: true })
      .extend({ hostSig: pipeTokenSchema }),
    leaseId: zUndefined().optional(),
  }),
]);

const sandboxClaimSchema = union([
  object({
    authorization: nodeTunnelTicketSchema,
    v3: sandboxV3ConnectSchema,
    grant: zUndefined().optional(),
  }),
  object({
    authorization: nodeTunnelTicketSchema,
    grant: nodeTunnelPipeGrantSchema,
    v3: zUndefined().optional(),
  }),
]);
export type SandboxClaim = zInfer<typeof sandboxClaimSchema>;

export const nodeTunnelContract = initContract().router({
  saveSandboxActivity: {
    method: "PUT",
    path: "/api/node-tunnel/sandbox/activity",
    headers: authHeadersSchema,
    body: runActivitySchema,
    responses: {
      200: object({ saved: boolean() }),
      ...sandboxErrors,
    },
    summary: "Save the latest activity for the calling sandbox's running chat",
  },
  sandboxActivity: {
    method: "POST",
    path: "/api/node-tunnel/sandbox/activity",
    headers: authHeadersSchema,
    body: object({
      previous: activityCursorSchema.optional(),
      nativePlan: boolean(),
    }).strict(),
    responses: {
      200: object({ current: activityCursorSchema.nullable() }),
      ...sandboxErrors,
    },
    summary:
      "Refresh live activity for the calling sandbox publisher's own run",
  },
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
      previousPipeId: pipeTokenSchema.optional(),
      previousLeaseId: uuid().optional(),
      targets: array(sandboxTargetSchema).min(1).max(32),
      irohTransport: irohSandboxTransportSchema.optional(),
    }).strict(),
    responses: {
      200: sandboxOfferSchema,
      ...sandboxErrors,
      503: apiErrorSchema,
    },
    summary:
      "Register or replace the waiting relay on the current running Sandbox",
  },
  releaseSandbox: {
    method: "POST",
    path: "/api/node-tunnel/sandbox/release",
    headers: authHeadersSchema,
    body: object({ nodeId: uuid() }).strict(),
    responses: { 200: object({ ok: literal(true) }), ...sandboxErrors },
    summary: "Stop advertising this Run's Sandbox node",
  },
  relayCity: {
    method: "GET",
    path: "/api/node-tunnel/relay-city",
    headers: authHeadersSchema,
    query: object({
      colo: string().regex(/^[A-Z]{3}$/),
      locale: string().max(32),
    }),
    responses: {
      200: object({ city: string().nullable() }),
      400: apiErrorSchema,
      401: apiErrorSchema,
    },
    summary: "Resolve a computer's relay edge code for the network display",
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
  delegate: {
    method: "POST",
    path: "/api/node-tunnel/delegate",
    headers: authHeadersSchema,
    body: object({
      connectionId: uuid(),
      services: nodeTunnelServicesSchema,
    }).strict(),
    responses: {
      200: object({
        ticket: string().min(1),
        ticketExp: number().int().positive(),
      }),
      ...sandboxErrors,
      503: apiErrorSchema,
    },
    summary: "Delegate a single revocable connection to okou-node pipe",
  },
  createTicket: {
    method: "POST",
    path: "/api/node-tunnel/tickets",
    query: object({
      service: zEnum(["control", "network"]).optional(),
      wake: literal("resources").optional(),
      rtcSocket: literal("1").optional(),
      rtcSession: uuid().optional(),
    }),
    headers: authHeadersSchema,
    body: object({
      connectionId: uuid(),
      services: nodeTunnelServicesSchema,
    }).strict(),
    responses: {
      200: nodeTunnelTicketSchema.extend({
        grant: nodeTunnelPipeGrantSchema.optional(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Issue a short-lived node ticket scoped to services on one Desktop or Node host",
  },
  pairStream: {
    method: "POST",
    path: "/api/node-tunnel/pair-stream",
    headers: authHeadersSchema,
    body: object({
      connectionId: uuid(),
      sessionId: uuid(),
      transport: literal("iroh").optional(),
      operation: zEnum(["terminal", "desktop"]),
    }).strict(),
    responses: {
      200: object({ pairId: uuid(), pairingKey: pipeTokenSchema }),
      ...sandboxErrors,
      503: apiErrorSchema,
    },
    summary: "Pair one interactive stream on a live browser Control session",
  },
  openTerminal: {
    method: "POST",
    path: "/api/node-tunnel/terminal",
    query: object({
      rtcSocket: literal("1").optional(),
      rtcSession: uuid().optional(),
    }),
    headers: authHeadersSchema,
    body: object({ connectionId: uuid() }).strict(),
    responses: {
      200: object({
        authorization: nodeTunnelTicketSchema,
        grant: nodeTunnelPipeGrantSchema,
        pairingKey: pipeTokenSchema,
      }),
      ...sandboxErrors,
      503: apiErrorSchema,
    },
    summary: "Pair a terminal view for a member or an exec-authorized run",
  },
  openDesktop: {
    method: "POST",
    path: "/api/node-tunnel/desktop",
    query: object({
      screen: literal("native"),
      rtcSocket: literal("1").optional(),
      rtcSession: uuid().optional(),
    }),
    headers: authHeadersSchema,
    body: object({ connectionId: uuid() }).strict(),
    responses: {
      200: object({
        authorization: nodeTunnelTicketSchema,
        grant: nodeTunnelPipeGrantSchema,
        screen: literal("native"),
        pairingKey: pipeTokenSchema,
      }),
      ...sandboxErrors,
      503: apiErrorSchema,
    },
    summary: "Pair a web session with an authorized device's native desktop",
  },
  createPipe: {
    method: "POST",
    path: "/api/node-tunnel/pipes",
    query: object({
      service: zEnum(["control", "network"]).optional(),
      rtcSocket: literal("1").optional(),
      rtcSession: uuid().optional(),
    }),
    headers: authHeadersSchema,
    body: object({
      services: nodeTunnelServicesSchema.optional(),
      connectionId: uuid(),
    }).strict(),
    responses: {
      200: nodeTunnelPipeGrantSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Authorize a relay pipe and wake the node so a client can open a node tunnel through pipe-worker",
  },
  connectV3: {
    method: "POST",
    path: "/api/node-tunnel/v3/connect",
    query: object({
      service: zEnum(["control", "network"]).optional(),
    }),
    headers: authHeadersSchema,
    body: object({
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
export type SandboxV3Connect = zInfer<typeof sandboxV3ConnectSchema>;
export type NodeTunnelV3ConnectResponse = zInfer<
  typeof nodeTunnelV3ConnectResponseSchema
>;

export type NodeTunnelService = zInfer<typeof nodeTunnelServiceSchema>;
export type NodeTunnelTicket = zInfer<typeof nodeTunnelTicketSchema>;
export type NodeTunnelPipeGrant = zInfer<typeof nodeTunnelPipeGrantSchema>;
