import {
  array,
  boolean,
  object,
  record,
  enum as zEnum,
  string,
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

export const catalogMcpSchema = object({
  servers: array(
    namedServerSchema.extend({
      toolPermissions: record(string(), zEnum(["allow", "deny"])).optional(),
    }),
  ).min(1),
  hasHttp: boolean(),
  oauthServer: serverIdSchema.optional(),
}).strict();
export type CatalogMcp = Infer<typeof catalogMcpSchema>;

export function onlyServiceRoutes(mcp: CatalogMcp | null) {
  return mcp !== null && !mcp.hasHttp;
}

// Automatic OAuth is bound to an exact resource. Never infer its audience
// from catalog order when there are additional public services.
export function serviceResource(mcp: CatalogMcp | null) {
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
