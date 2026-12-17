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

// Immutable single-endpoint rows and new service collections share the same
// reader. Only restricted servers carry a map of preset names to defaults.
export const catalogMcpSchema = union([
  connectorMcpSchema,
  object({
    servers: array(
      namedServerSchema.extend({
        toolPermissions: record(string(), zEnum(["allow", "deny"])).optional(),
      }),
    ).min(1),
    hasHttp: boolean(),
    oauthServer: serverIdSchema.optional(),
  }).strict(),
]);
type CatalogMcp = Infer<typeof catalogMcpSchema>;

export function serviceServers(mcp: CatalogMcp | null | undefined): (Infer<
  typeof connectorMcpSchema
> & {
  id?: string;
  toolPermissions?: Record<string, "allow" | "deny">;
})[] {
  if (!mcp) return [];
  return "servers" in mcp ? mcp.servers : [mcp];
}

export function onlyServiceRoutes(mcp: CatalogMcp | undefined) {
  return mcp !== undefined && (!("servers" in mcp) || !mcp.hasHttp);
}

// Automatic OAuth is bound to an exact resource. Never infer its audience
// from catalog order when there are additional public services.
export function serviceResource(mcp: CatalogMcp | undefined) {
  if (!mcp || !("servers" in mcp)) return mcp;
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
