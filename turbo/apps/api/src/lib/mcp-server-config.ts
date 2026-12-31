import { env } from "./env";

// Request the complete initial grant even when clients cannot add scopes later.
export const MCP_DEFAULT_SCOPES = [
  "openid",
  "email",
  "profile",
  "user:org:read",
  "okou:chat:read",
  "okou:project:read",
  "okou:subscription:read",
  "okou:chat:send",
  "okou:chat:manage",
  "okou:run:cancel",
  "okou:remote:read",
  "okou:remote:connect",
  "okou:connector:read",
  "okou:connector:request",
  "offline_access",
] as const;

export const DEBUG_MCP_RESOURCE = "https://debug.okou.ai/mcp";

export function clerkMcpEnabled(): boolean {
  return env("MCP_CLERK_ENABLED") === "true";
}

function configuredUrl(value: string): URL {
  const url = new URL(value);
  if (
    url.protocol !== "https:" ||
    url.username ||
    url.password ||
    url.search ||
    url.hash
  ) {
    throw new Error(
      "MCP identities must be HTTPS URLs without credentials, query or fragment",
    );
  }
  return url;
}

export function mcpServerConfig() {
  const resource = env("MCP_RESOURCE_URL");
  const issuer = env("MCP_OAUTH_ISSUER");
  if (!resource || !issuer) {
    return undefined;
  }
  const resourceUrl = configuredUrl(resource);
  configuredUrl(issuer);
  if (resourceUrl.pathname !== "/mcp") {
    throw new Error("MCP_RESOURCE_URL must identify the /mcp endpoint");
  }
  return {
    // Keep the API origin for device enrollment and ordinary Web API grants.
    // A preview or staging deployment only owns its own resource.
    resource,
    issuer,
    resources:
      resource === "https://api.okou.ai/mcp"
        ? [resource, "https://okou.ai/mcp"]
        : resource,
  };
}
