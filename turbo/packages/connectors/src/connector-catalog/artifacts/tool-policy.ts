import type { ToolFirewall } from "./v5";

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

export function eligiblePresets(slug: string, policy: ToolFirewall) {
  return Object.entries(policy.tools).filter(([name]) => {
    return productAllowsTool(slug, name);
  });
}
