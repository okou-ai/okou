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
