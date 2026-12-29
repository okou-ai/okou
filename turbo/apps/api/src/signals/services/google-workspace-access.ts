import type { FirewallPolicy } from "@okouai/connectors/firewall-types";
import {
  GMAIL_MCP_ENDPOINT,
  productAllowsTool,
  isGmailConnector,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

export const DRIVE_MCP_ENDPOINT = "https://drivemcp.googleapis.com/mcp/v1";
export const DRIVE_MCP = "google-workspace-drive-mcp";
export const SLIDES_MCP = "google-workspace-slides-mcp";

export function workspaceMcpService(slug: string) {
  switch (slug) {
    case "google-gmail-mcp": {
      return { label: "Gmail", endpoint: GMAIL_MCP_ENDPOINT };
    }
    case DRIVE_MCP: {
      return {
        label: "Google Drive",
        endpoint: DRIVE_MCP_ENDPOINT,
      };
    }
    case SLIDES_MCP: {
      return {
        label: "Google Slides",
        endpoint: "https://slidesmcp.googleapis.com/mcp/v1",
      };
    }
    default: {
      return undefined;
    }
  }
}

export function workspaceMcpOnly(context: FeatureSwitchContext) {
  return isFeatureEnabled(FeatureSwitchKey.GoogleOAuthRemediation, context);
}

export function hasLegacyWorkspaceSkill(slug: string) {
  return slug === "gmail" || slug === "google-drive";
}

// The Docs and Sheets collectors also list recent Drive files before sampling
// their contents. This does not govern user-initiated editor calls.
export function blocksWorkspaceOnboarding(
  slug: string,
  context: FeatureSwitchContext,
) {
  return (
    (isGmailConnector(slug) ||
      ["google-drive", "google-docs", "google-sheets"].includes(slug)) &&
    workspaceMcpOnly(context)
  );
}

// A matching endpoint still needs catalog, account and tool authorization.
export function permitsGmailEndpoint(endpoint: string | undefined) {
  return [
    GMAIL_MCP_ENDPOINT,
    "https://workspacemcp.googleapis.com/mcp/v1",
  ].some((base) => {
    return endpoint === base || endpoint === base + "self";
  });
}

// The catalog declares the capability but keeps direct Runner delivery denied.
// A member denial still wins over server-side forwarding.
export function canForwardGmail(
  slug: string,
  server: { endpoint: string; toolPermissions?: FirewallPolicy["policies"] },
  features: FeatureSwitchContext | undefined,
  overrides?: FirewallPolicy["policies"],
) {
  return (
    isGmailConnector(slug) &&
    features !== undefined &&
    productAllowsTool(slug, "forward", {
      enabled: workspaceMcpOnly(features),
      endpoint: server.endpoint,
    }) &&
    !!server.toolPermissions &&
    Object.hasOwn(server.toolPermissions, "forward") &&
    overrides?.forward !== "deny" &&
    overrides?.["messages.send"] !== "deny"
  );
}
