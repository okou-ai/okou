import { object, string, enum as zEnum, type infer as Infer } from "zod";
import type { httpFirewallSchema } from "./artifacts";
import type { firewallAuthSchema } from "./firewall";
import type { connectorMcpSchema } from "./source";

export const toolNameSchema = string()
  .regex(/^[A-Za-z0-9_.-]{1,128}$/u)
  .refine((name) => {
    return (
      name !== "all" &&
      name !== "__unknown__" &&
      !Object.hasOwn(Object.prototype, name)
    );
  });

export const toolPresetSchema = object({
  defaultPolicy: zEnum(["allow", "deny"]),
  description: string().min(1).max(2048).optional(),
  category: string().min(1).max(128).optional(),
}).strict();

// Validate the selected OAuth access-token binding without resolving credentials.
export function toolAccessTokenName(auth: Infer<typeof firewallAuthSchema>) {
  // Tool-scoped requests must use only the selected account access token.
  if (
    !auth.headers?.Authorization ||
    Object.keys(auth).length !== 1 ||
    Object.keys(auth.headers).length !== 1
  ) {
    return null;
  }
  const match =
    /^[A-Za-z][A-Za-z0-9._~-]* \$\{\{ *secrets\.([A-Z][A-Z0-9_]*) *\}\}$/u.exec(
      auth.headers.Authorization,
    );
  return match?.[1] ?? null;
}

// Only prepared entries contain lookup tables. The published catalog has
// exactly one declaration for each server, credential binding and tool.
export interface ToolPolicy {
  kind: "mcp";
  servers: Record<string, Infer<typeof connectorMcpSchema>>;
  http: Infer<typeof httpFirewallSchema>;
  // One permission per name, with independent MCP routes.
  permissions: Record<
    string,
    Infer<typeof toolPresetSchema> & { servers?: string[] }
  >;
}

export const GMAIL_MCP_ENDPOINT = "https://gmailmcp.googleapis.com/mcp/v1";

export function isGmailConnector(
  slug: string,
): slug is "gmail" | "google-gmail-mcp" {
  return slug === "gmail" || slug === "google-gmail-mcp";
}

// Do not let an unclassified Gmail mutation bypass draft review by asking
// for a tool grant. Existing trusted mail flows have their own authorization.
export function productAllowsTool(
  slug: string,
  name: string,
  // Only the trusted Gmail MCP client can execute this tool. Never grant
  // direct delivery to the Runner or through the permission editor.
  gmailForward?: { enabled: boolean; endpoint: string },
) {
  // Unlisted MCP tools are normally requestable. Keep People read-only and
  // Calendar limited to the event operations reviewed for this rollout.
  if (slug === "google-workspace-people-mcp") {
    return [
      "get_user_profile",
      "search_contacts",
      "search_directory_people",
    ].includes(name);
  }
  if (slug === "google-workspace-calendar-mcp") {
    return [
      "get_event",
      "list_calendars",
      "list_events",
      "search_events",
      "suggest_time",
      "create_event",
      "delete_event",
      "respond_to_event",
      "update_event",
    ].includes(name);
  }
  if (isGmailConnector(slug) && name === "forward") {
    return (
      gmailForward?.enabled === true &&
      gmailForward.endpoint === GMAIL_MCP_ENDPOINT
    );
  }
  // Standalone MCP accounts have no trusted attachment-preserving edit flow.
  if (slug === "google-gmail-mcp" && name === "update_draft") {
    return false;
  }
  if (
    !isGmailConnector(slug) ||
    name === "get_send_as" ||
    name === "list_send_as"
  ) {
    return true;
  }
  return (
    /^(?:get|list|search|read|create|update|delete|trash|untrash|modify|batch_modify|archive|mark|unmark|label|unlabel|add|remove|move|apply|download|restore)_/u.test(
      name,
    ) &&
    !/(?:send|forward|reply|dispatch|deliver|redirect|execute|batch_request)/iu.test(
      name,
    )
  );
}

export function eligiblePresets(slug: string, policy: ToolPolicy) {
  return Object.entries(policy.permissions).filter(([name, permission]) => {
    return !permission.servers || productAllowsTool(slug, name);
  });
}
