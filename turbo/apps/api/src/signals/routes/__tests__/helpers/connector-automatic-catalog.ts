import { mcpEndpointFirewallBase } from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import { API_TEST_CONNECTOR_CATALOG } from "../../../../test-fixtures/connector-catalog";

export function automaticMcpCatalogFixture(
  variant:
    | "none"
    | "oauth"
    | "query"
    | "static-headers"
    | "declared-scopes"
    | "provider-prompt"
    | "explicit-prompt" = "oauth",
) {
  const slug = `automatic-mcp-${variant}`;
  const connector = API_TEST_CONNECTOR_CATALOG.connectors.find((entry) => {
    return entry.slug === slug;
  });
  const server = connector?.firewall.servers?.[0];
  if (!server) {
    throw new Error("Expected the shared automatic MCP server");
  }
  const firewallAuthHeaders = { ...server.auth.headers };
  return {
    slug,
    methodId: "smart-connect",
    endpoint: server.endpoint,
    firewallBase: mcpEndpointFirewallBase(server.endpoint),
    firewallAuthHeaders,
    target: { kind: "builtin" as const, connectorSlug: slug },
  };
}
