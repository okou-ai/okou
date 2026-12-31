import { GMAIL_MCP_ENDPOINT } from "./tool-policy";

// The CLI and the credential boundary must agree on the exact built-in route.
export const workspaceServices = {
  "google-gmail-mcp": { label: "Gmail", endpoint: GMAIL_MCP_ENDPOINT },
  "google-workspace-drive-mcp": {
    label: "Google Drive",
    endpoint: "https://drivemcp.googleapis.com/mcp/v1",
  },
  "google-workspace-slides-mcp": {
    label: "Google Slides",
    endpoint: "https://slidesmcp.googleapis.com/mcp/v1",
  },
  "google-workspace-docs-mcp": {
    label: "Google Docs",
    endpoint: "https://docsmcp.googleapis.com/mcp/v1",
  },
  "google-workspace-sheets-mcp": {
    label: "Google Sheets",
    endpoint: "https://sheetsmcp.googleapis.com/mcp/v1",
  },
  "google-workspace-calendar-mcp": {
    label: "Google Calendar",
    endpoint: "https://calendarmcp.googleapis.com/mcp/v1",
  },
  "google-workspace-people-mcp": {
    label: "Google Contacts",
    endpoint: "https://people.googleapis.com/mcp/v1",
  },
} as const;

export type WorkspaceMcpSlug = keyof typeof workspaceServices;

export function isWorkspaceService(slug: string): slug is WorkspaceMcpSlug {
  return Object.hasOwn(workspaceServices, slug);
}

// Legacy Drive also serves Slides. Requests for that route are handled by URL.
export const workspaceReplacements: ReadonlyMap<string, WorkspaceMcpSlug> =
  new Map([
    ["gmail", "google-gmail-mcp"],
    ["google-drive", "google-workspace-drive-mcp"],
    ["google-docs", "google-workspace-docs-mcp"],
    ["google-sheets", "google-workspace-sheets-mcp"],
    ["google-calendar", "google-workspace-calendar-mcp"],
    ["google-contacts", "google-workspace-people-mcp"],
  ]);
