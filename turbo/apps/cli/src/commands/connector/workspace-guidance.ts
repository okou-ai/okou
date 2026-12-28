import type { McpConnector } from "@okouai/api-contracts/contracts/mcp-connectors";
import type { ConnectorCheckDiagnosticResult } from "@okouai/api-contracts/contracts/connector-check";
import {
  GMAIL_MCP_ENDPOINT,
  isGmailConnector,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  type ConnectorDiagnosticRequest,
  listRunMcpConnectors,
} from "../../lib/api/domains/connectors";
import { decodeSandboxTokenPayload } from "../../lib/api/sandbox-token";
import { googleAgentRequirements } from "../../lib/okou-env";
import { connectorActionCallbackAvailable } from "./action-url";
import type { RunConnectorAccountLookup } from "./run-account-context";

const workspaceServices = {
  "google-gmail-mcp": { name: "Gmail", endpoint: GMAIL_MCP_ENDPOINT },
  "google-workspace-drive-mcp": {
    name: "Google Drive",
    endpoint: "https://drivemcp.googleapis.com/mcp/v1",
  },
  "google-workspace-slides-mcp": {
    name: "Google Slides",
    endpoint: "https://slidesmcp.googleapis.com/mcp/v1",
  },
};

type WorkspaceMcpSlug = keyof typeof workspaceServices;

export function isWorkspaceService(slug: string): slug is WorkspaceMcpSlug {
  return Object.hasOwn(workspaceServices, slug);
}

export function isWorkspaceRoute(route: McpConnector, slug: string) {
  return (
    isWorkspaceService(slug) &&
    route.slug === slug &&
    route.target.kind === "builtin" &&
    route.target.connectorSlug === slug &&
    route.endpoint === workspaceServices[slug].endpoint &&
    route.connectionStatus === "connected"
  );
}

export function requiresWorkspaceService(
  slug: WorkspaceMcpSlug,
  access: ReturnType<typeof googleAgentRequirements>,
) {
  switch (slug) {
    case "google-gmail-mcp":
      return access.gmailMcpOnly;
    case "google-workspace-drive-mcp":
      return access.driveMcpOnly;
    case "google-workspace-slides-mcp":
      return access.slidesMcpOnly;
  }
}

export function workspaceRequirement(slug: string) {
  const access = googleAgentRequirements();
  // Without a URL, the old skill and account are shared by both file services.
  if (slug === "google-drive" && !access.slidesMcpOnly) return undefined;
  const official = isGmailConnector(slug)
    ? "google-gmail-mcp"
    : slug === "google-drive"
      ? "google-workspace-drive-mcp"
      : slug;
  if (
    !isWorkspaceService(official) ||
    !requiresWorkspaceService(official, access)
  )
    return undefined;
  const { name } = workspaceServices[official];
  const command = `okou connector search ${official} --json`;
  return {
    command,
    message: `Use the official ${name} tools for agent tasks. Check access with ${command}. Stop if access is denied or unavailable.`,
  };
}

export function diagnosticRequirement(
  diagnostic: ConnectorCheckDiagnosticResult,
  request: ConnectorDiagnosticRequest,
) {
  const target =
    "connector" in diagnostic
      ? diagnostic.connector.target
      : diagnostic.outcome === "target-unavailable"
        ? diagnostic.target
        : undefined;
  if (target?.kind !== "builtin") return undefined;
  // Legacy Drive also carries Slides routes. An unavailable diagnostic
  // includes only the target, so keep the original request for routing.
  if (target.connectorSlug === "google-drive" && request.mode === "url") {
    return workspaceRequirement(
      URL.parse(request.url)?.origin === "https://slides.googleapis.com"
        ? "google-workspace-slides-mcp"
        : "google-workspace-drive-mcp",
    );
  }
  return workspaceRequirement(target.connectorSlug);
}

// Published bundles are member-scoped. A generated skill needs the exact
// admitted Run route. Search never lists tools or contacts the provider.
export async function workspaceMcpGuidance(
  slug: WorkspaceMcpSlug,
  account?: RunConnectorAccountLookup,
): Promise<{
  status: "ready" | "setup" | "unavailable";
  guidance: string;
}> {
  const { name: service } = workspaceServices[slug];
  if (
    account?.state === "context-unavailable" ||
    account?.state === "metadata-unavailable"
  ) {
    return {
      status: "setup",
      guidance: `${service} account information is unavailable. Review account access before starting a new Run.`,
    };
  }
  if (account?.state !== "available") {
    const approval =
      account && connectorActionCallbackAvailable()
        ? ` For a disabled account, request owner approval with okou connector account switch-request ${slug} --connection-id <uuid> --callback-prompt "<prompt>".`
        : "";
    return {
      status: "setup",
      guidance: `Check okou connector account list ${slug} --json before connecting.${approval} Verify access with okou mcp list --json in a Run.`,
    };
  }
  if (account.metadata.connectionStatus !== "connected") {
    return {
      status: "setup",
      guidance: `Reconnect the selected ${service} account. After sign-in, verify access with okou mcp list --json in a new Run.`,
    };
  }
  // The generated guide selects by slug. Multiple servers must all resolve
  // to the same admitted account for that command to be unambiguous.
  const routes = decodeSandboxTokenPayload()
    ? (await listRunMcpConnectors()).filter((route) => {
        return route.slug === slug && route.runtimeAvailable;
      })
    : [];
  const available =
    routes.length > 0 &&
    routes.every((route) => {
      return (
        isWorkspaceRoute(route, slug) &&
        route.connectionId === account.connectionId
      );
    });
  if (!available) {
    return {
      status: "unavailable",
      guidance: `${service} is unavailable for this Run account. Stop and verify the selected connection with okou mcp list --json.`,
    };
  }
  return {
    status: "ready",
    guidance: `Use only the official ${service} tools. Inspect permissions with okou mcp list-tools ${slug} --json. If approval is required, share the exact approval link and wait. Stop on denial or missing access.`,
  };
}
