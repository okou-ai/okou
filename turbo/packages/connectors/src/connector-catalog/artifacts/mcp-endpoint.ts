import {
  array,
  boolean,
  object,
  record,
  enum as zEnum,
  string,
  union,
  type infer as Infer,
} from "zod";
import { connectorMcpSchema } from "./source";

const serverIdSchema = string()
  .regex(/^[a-z][a-z0-9_-]{0,63}$/u)
  .refine((id) => {
    return !Object.hasOwn(Object.prototype, id);
  });

export const namedServerSchema = connectorMcpSchema.extend({
  id: serverIdSchema,
});

const servicesSchema = object({
  servers: array(
    namedServerSchema.extend({
      toolPermissions: record(string(), zEnum(["allow", "deny"])).optional(),
    }),
  ).min(1),
  hasHttp: boolean(),
  oauthServer: serverIdSchema.optional(),
}).strict();
export type CatalogMcp = Infer<typeof servicesSchema>;

// #56599 retires the single-endpoint encoding after v4 rows and snapshots drain.
export const storedMcpSchema = union([servicesSchema, connectorMcpSchema]);
export type StoredMcp = Infer<typeof storedMcpSchema>;

export function readCatalogMcp(mcp: StoredMcp): CatalogMcp {
  if ("servers" in mcp) return mcp;
  // Match the single-server conversion used when publishing the same resource.
  return { servers: [{ ...mcp, id: "primary" }], hasHttp: false };
}

export function onlyServiceRoutes(mcp: CatalogMcp | undefined) {
  return mcp !== undefined && !mcp.hasHttp;
}

// Automatic OAuth is bound to an exact resource. Never infer its audience
// from catalog order when there are additional public services.
export function serviceResource(mcp: CatalogMcp | undefined) {
  if (!mcp) return undefined;
  const service =
    mcp.servers.length === 1
      ? mcp.servers[0]
      : mcp.servers.find(({ id }) => {
          return id === mcp.oauthServer;
        });
  return service
    ? { transport: service.transport, endpoint: service.endpoint }
    : undefined;
}

/** Project a validated MCP request endpoint to its query-free network scope. */
export function mcpEndpointFirewallBase(endpoint: string): string {
  const url = new URL(endpoint);
  url.search = "";
  return url.href;
}
