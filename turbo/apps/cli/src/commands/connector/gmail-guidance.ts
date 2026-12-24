import type { ConnectorCheckDiagnosticResult } from "@okouai/api-contracts/contracts/connector-check";
import { isGmailConnector } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { listRunMcpConnectors } from "../../lib/api/domains/connectors";
import { decodeSandboxTokenPayload } from "../../lib/api/sandbox-token";
import { workspaceMcpOnly } from "../../lib/okou-env";
import { connectorActionCallbackAvailable } from "./action-url";
import type { RunConnectorAccountLookup } from "./run-account-context";

export const GMAIL_MCP_SEARCH = "okou connector search google-gmail-mcp --json";
export const GMAIL_MCP_REQUIRED = `Gmail agent tasks require the official MCP tools. Check access with ${GMAIL_MCP_SEARCH}. Stop if access is denied or unavailable.`;

export function requiresGmailMcp(diagnostic: ConnectorCheckDiagnosticResult) {
  const target =
    "connector" in diagnostic
      ? diagnostic.connector.target
      : diagnostic.outcome === "target-unavailable"
        ? diagnostic.target
        : undefined;
  return (
    target?.kind === "builtin" &&
    isGmailConnector(target.connectorSlug) &&
    workspaceMcpOnly()
  );
}

// Published bundles are member-scoped. A generated skill needs the exact
// admitted Run route. Search never lists tools or contacts the provider.
export async function gmailMcpGuidance(
  account?: RunConnectorAccountLookup,
): Promise<{
  status: "ready" | "setup" | "unavailable";
  guidance: string;
}> {
  if (
    account?.state === "context-unavailable" ||
    account?.state === "metadata-unavailable"
  ) {
    return {
      status: "setup",
      guidance:
        "Gmail MCP account information is unavailable. Review account access before starting a new Run.",
    };
  }
  if (account?.state !== "available") {
    const approval =
      account && connectorActionCallbackAvailable()
        ? ' For a disabled account, request owner approval with okou connector account switch-request google-gmail-mcp --connection-id <uuid> --callback-prompt "<prompt>".'
        : "";
    return {
      status: "setup",
      guidance: `Check okou connector account list google-gmail-mcp --json before connecting.${approval} Verify access with okou mcp list --json in a Run.`,
    };
  }
  if (account.metadata.connectionStatus !== "connected") {
    return {
      status: "setup",
      guidance:
        "Reconnect the selected google-gmail-mcp account. After sign-in, verify access with okou mcp list --json in a new Run.",
    };
  }
  // The generated guide selects by slug. Multiple servers must all resolve
  // to the same admitted account for that command to be unambiguous.
  const routes = decodeSandboxTokenPayload()
    ? (await listRunMcpConnectors()).filter((route) => {
        return route.slug === "google-gmail-mcp" && route.runtimeAvailable;
      })
    : [];
  const available =
    routes.length > 0 &&
    routes.every((route) => {
      return (
        route.target.kind === "builtin" &&
        route.target.connectorSlug === "google-gmail-mcp" &&
        route.connectionId === account.connectionId &&
        route.connectionStatus === "connected"
      );
    });
  if (!available) {
    return {
      status: "unavailable",
      guidance:
        "Gmail MCP is unavailable for this Run account. Stop and verify the selected connection with okou mcp list --json.",
    };
  }
  return {
    status: "ready",
    guidance:
      "Use only the official Gmail MCP tools. Inspect permissions with okou mcp list-tools google-gmail-mcp --json. If approval is required, share the exact approval link and wait. Stop on denial or missing access.",
  };
}
