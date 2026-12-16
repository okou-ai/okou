import { object, string, enum as zEnum, type infer as Infer } from "zod";
import type { httpFirewallSchema } from "./artifacts";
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

// The API may inject only the selected account's access token. Compile the
// declared Authorization scheme and runtime alias without reading any secret.
export function toolAuthorization(template: string) {
  const match =
    /^([A-Za-z][A-Za-z0-9._~-]*) \$\{\{ *secrets\.([A-Z][A-Z0-9_]*) *\}\}$/u.exec(
      template,
    );
  const scheme = match?.[1];
  const environmentName = match?.[2];
  return scheme && environmentName ? { scheme, environmentName } : null;
}

// Only prepared entries contain lookup tables. The published catalog has
// exactly one declaration for each server, credential binding and tool.
export interface ToolPolicy {
  kind: "mcp";
  servers: Record<
    string,
    Infer<typeof connectorMcpSchema> & {
      auth: NonNullable<ReturnType<typeof toolAuthorization>>;
    }
  >;
  http?: Infer<typeof httpFirewallSchema>;
  // One permission per name, with independent MCP routes.
  permissions: Record<
    string,
    Infer<typeof toolPresetSchema> & { servers?: string[] }
  >;
}

// Do not let an unclassified Gmail mutation bypass draft review by asking
// for a tool grant. Existing trusted mail flows have their own authorization.
export function productAllowsTool(slug: string, name: string) {
  if (slug !== "gmail" || name === "get_send_as" || name === "list_send_as") {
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
