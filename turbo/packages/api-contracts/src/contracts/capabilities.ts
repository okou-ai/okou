/**
 * Additional permissions that vary by Run. Ordinary Run access follows the verified token scope.
 */
export const CAPABILITIES = [
  "subscription-usage:read",
  "wechat:read",
  "wechat:write",
  "lark:read",
  "lark:write",
  "banking:read",
  "data-search:read",
  "computer-use:write",
  "computer-use:update",
  "computer-use:shell:write",
  "sandbox-node:publish",
] as const;

/** Inferred union type of all Okou run capabilities. */
export type Capability = (typeof CAPABILITIES)[number];
