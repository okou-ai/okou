import {
  boolean,
  enum as zEnum,
  number,
  object,
  record,
  string,
  unknown as zUnknown,
  uuid,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { connectorSlugSchema } from "./connector-identity";
import { apiErrorSchema } from "./errors";
import {
  irohEndpointIdSchema,
  nodeTunnelV3ConnectResponseSchema,
} from "./node-tunnel";

const device = object({
  deviceId: uuid(),
  service: zEnum(["control", "network"]),
}).strict();
const digest = string().regex(/^[a-f0-9]{64}$/);
const responses = {
  200: record(string(), zUnknown()),
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema,
  503: apiErrorSchema,
};
const post = { method: "POST", headers: authHeadersSchema, responses } as const;

// Only the authenticated, in-process MCP route slice mounts these operations.
export const mcpConnectContract = initContract().router({
  enroll: {
    ...post,
    path: "/internal/mcp/remote/enroll",
    body: object({ deviceId: uuid().optional() }).strict(),
  },
  list: {
    ...post,
    path: "/internal/mcp/remote/list",
    body: object({ actionId: uuid().optional() }).strict(),
  },
  requestAccess: {
    ...post,
    path: "/internal/mcp/remote/request-access",
    body: device.extend({ reason: string().trim().min(1).max(500).optional() }),
  },
  connect: {
    ...post,
    path: "/internal/mcp/remote/connect",
    body: device.extend({ challenge: digest }),
  },
  search: {
    ...post,
    path: "/internal/mcp/connector/search",
    body: object({
      query: string().trim().max(128).optional(),
      connectedOnly: boolean().optional(),
      limit: number().int().min(1).max(20).optional(),
    }).strict(),
  },
  request: {
    ...post,
    path: "/internal/mcp/connector/request",
    responses: {
      ...responses,
      403: apiErrorSchema.extend({ authorizationUrl: string().optional() }),
    },
    body: object({
      connector: connectorSlugSchema,
      account: uuid().optional(),
      method: zEnum(["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE"]),
      url: string().min(1).max(8192),
      headers: record(string().min(1).max(128), string().max(4096)).optional(),
      body: zUnknown().optional(),
    }).strict(),
  },
});

// The native client proves possession separately. This route accepts no general
// Okou credential and returns only one operation for a particular device.
export const mcpDialerContract = initContract().router({
  ticket: {
    method: "POST",
    path: "/api/mcp/remote/ticket",
    body: object({
      permit: string().min(1).max(8192),
      verifier: digest,
      operation: zEnum([
        "connect",
        "exec",
        "fs",
        "resources",
        "chrome",
        "chrome-profiles",
        "agent-pty",
        "agent-sessions",
        "tcp",
      ]),
      renewEndpoint: irohEndpointIdSchema.optional(),
    }).strict(),
    responses: {
      ...responses,
      200: nodeTunnelV3ConnectResponseSchema.extend({
        expiresAt: number().int(),
      }),
    },
  },
});
