import {
  array,
  literal,
  union,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

/** Capability a Desktop/Gateway host advertises when it runs the resident node tunnel. */
export const NODE_TUNNEL_CAPABILITY = "node.tunnel.v2";

const nodeTunnelServiceSchema = zEnum([
  "svc:meta",
  "svc:fs",
  "svc:exec",
  "tcp",
]);

const nodeTunnelServicesSchema = array(nodeTunnelServiceSchema)
  .min(1)
  .refine(
    (services) => {
      return new Set(services).size === services.length;
    },
    { message: "Services must be unique" },
  );

const pipeTokenSchema = string().regex(/^[A-Za-z0-9_-]{43}$/);

const nodeTunnelTicketSchema = object({
  ticket: string().min(1),
  ticketExp: number().int().positive(),
  nodeId: string(),
  localPort: number().int().min(1).max(65_535).nullable(),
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
  relayUrl: string().min(1),
});

/** Canonical, exact targets only. A TCP wildcard is never a sandbox grant. */
export const sandboxTargetSchema = union([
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
const sandboxOfferSchema = object({
  runId: uuid(),
  nodeId: uuid(),
  leaseSeconds: number().int().positive(),
  keys: array(object({ kid: string(), publicKey: pipeTokenSchema })),
  grant: nodeTunnelPipeGrantSchema
    .omit({ clientSig: true })
    .extend({ hostSig: pipeTokenSchema }),
});
export type SandboxOffer = zInfer<typeof sandboxOfferSchema>;

export const nodeTunnelContract = initContract().router({
  offerSandbox: {
    method: "POST",
    path: "/api/node-tunnel/sandbox/offer",
    headers: authHeadersSchema,
    body: object({
      nodeId: uuid(),
      previousPipeId: pipeTokenSchema.optional(),
      targets: array(sandboxTargetSchema).min(1).max(32),
    }).strict(),
    responses: { 200: sandboxOfferSchema, ...sandboxErrors },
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
  renewSandbox: {
    method: "POST",
    path: "/api/node-tunnel/sandbox/renew",
    headers: authHeadersSchema,
    body: object({
      runId: uuid(),
      nodeId: uuid(),
      target: sandboxTargetSchema,
    }).strict(),
    responses: { 200: nodeTunnelTicketSchema, ...sandboxErrors },
    summary: "Renew an exact service ticket while its publisher is active",
  },
  connectSandbox: {
    method: "POST",
    path: "/api/node-tunnel/sandbox/connect",
    headers: authHeadersSchema,
    body: object({ runId: uuid(), target: sandboxTargetSchema }).strict(),
    responses: {
      200: object({
        grant: nodeTunnelPipeGrantSchema,
        instanceId: uuid(),
        authorization: nodeTunnelTicketSchema,
      }),
      ...sandboxErrors,
    },
    summary:
      "Claim the waiting relay for one published service on your running Sandbox",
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
  createTicket: {
    method: "POST",
    path: "/api/node-tunnel/tickets",
    headers: authHeadersSchema,
    body: object({
      connectionId: uuid(),
      services: nodeTunnelServicesSchema,
    }).strict(),
    responses: {
      200: nodeTunnelTicketSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Issue a short-lived node ticket scoped to services on one Desktop or Gateway host",
  },
  createPipe: {
    method: "POST",
    path: "/api/node-tunnel/pipes",
    headers: authHeadersSchema,
    body: object({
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
});

export type NodeTunnelService = zInfer<typeof nodeTunnelServiceSchema>;
export type NodeTunnelTicket = zInfer<typeof nodeTunnelTicketSchema>;
export type NodeTunnelPipeGrant = zInfer<typeof nodeTunnelPipeGrantSchema>;
