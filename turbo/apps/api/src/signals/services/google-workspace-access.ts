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
import { googleRemediationSwitch } from "@okouai/core/feature-switch-key";
import {
  isWorkspaceService,
  workspaceServices,
  workspaceReplacements,
} from "@okouai/connectors/connector-catalog/artifacts/google-workspace";

export const DRIVE_MCP = "google-workspace-drive-mcp";
export const DRIVE_MCP_ENDPOINT = workspaceServices[DRIVE_MCP].endpoint;
export const SLIDES_MCP = "google-workspace-slides-mcp";

export function workspaceMcpService(slug: string) {
  return isWorkspaceService(slug) ? workspaceServices[slug] : undefined;
}

export function workspaceMcpOnly(
  context: FeatureSwitchContext,
  source = "gmail",
) {
  return isFeatureEnabled(googleRemediationSwitch(source), context);
}

export function googleAgentAccess(context: FeatureSwitchContext) {
  return {
    workspaceMcpOnly: workspaceMcpOnly(context),
    docsMcpOnly: workspaceMcpOnly(context, "google-docs"),
    sheetsMcpOnly: workspaceMcpOnly(context, "google-sheets"),
  };
}

export function hasLegacyWorkspaceSkill(slug: string) {
  return workspaceReplacements.has(slug);
}

export function hidesLegacyWorkspaceSkill(
  slug: string,
  access: ReturnType<typeof googleAgentAccess>,
) {
  if (slug === "gmail" || slug === "google-drive") {
    return access.workspaceMcpOnly;
  }
  if (slug === "google-docs") {
    return access.docsMcpOnly;
  }
  if (slug === "google-sheets") {
    return access.sheetsMcpOnly;
  }
  return false;
}

export function isLegacyFileConnector(slug: string) {
  return (
    slug === "google-drive" ||
    slug === "google-docs" ||
    slug === "google-sheets"
  );
}

// The Docs and Sheets collectors also list recent Drive files before sampling
// their contents. This does not govern user-initiated editor calls.
export function blocksWorkspaceOnboarding(
  slug: string,
  context: FeatureSwitchContext,
) {
  if (isGmailConnector(slug)) {
    return workspaceMcpOnly(context);
  }
  return (
    isLegacyFileConnector(slug) &&
    (workspaceMcpOnly(context, DRIVE_MCP) ||
      (slug !== "google-drive" && workspaceMcpOnly(context, slug)))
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
