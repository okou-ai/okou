import {
  array,
  literal,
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
