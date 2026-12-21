import type { FirewallPolicy } from "@okouai/connectors/firewall-types";
import {
  productAllowsTool,
  isGmailConnector,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

export function workspaceMcpOnly(context: FeatureSwitchContext) {
  return isFeatureEnabled(FeatureSwitchKey.GoogleOAuthRemediation, context);
}

// Only official Workspace connectors are in scope. A matching endpoint still
// needs catalog, account and tool authorization at MCP admission.
const servers = {
  gmail: "gmail",
  "google-gmail-mcp": "gmail",
  "google-drive": "drive",
  "google-docs": "docs",
  "google-sheets": "sheets",
  "google-calendar": "calendar",
  "google-contacts": "people",
  "google-forms": null,
  "google-meet": null,
  "google-slides": "slides",
  "google-chat": "chat",
  "google-tasks": "tasks",
} as const;

export function isWorkspaceConnector(
  slug: string,
): slug is keyof typeof servers {
  return Object.hasOwn(servers, slug);
}

export function permitsWorkspaceEndpoint(
  slug: keyof typeof servers,
  endpoint: string | undefined,
) {
  const name = servers[slug];
  if (!name || !endpoint) {
    return false;
  }
  return [name, "workspace"].some((id) => {
    const base = "https://" + id + "mcp.googleapis.com/mcp/v1";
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
    (slug === "gmail" ||
      isFeatureEnabled(FeatureSwitchKey.GmailMcpConnector, features)) &&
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
