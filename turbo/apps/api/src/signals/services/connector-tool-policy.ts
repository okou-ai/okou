import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-types";
import { command } from "ccstate";
import { eq, ne, and, count, sql } from "drizzle-orm";
import { connectorCatalogEntries } from "@okouai/db/runtime/connector-catalog";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import { eligiblePresets } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import type { ToolPolicy } from "@okouai/connectors/connector-catalog/artifacts/v5";
import type { PublicConnectorCatalogPermissionDetail } from "@okouai/api-contracts/contracts/connector-catalog";
import { db$ } from "../external/db";
import {
  toolPolicyCondition,
  type ToolOwner,
  type ToolView,
} from "./connector-tool-route";

// A personal grant records a previously verified name. Only a single server
// can resolve that name locally when the catalog has no preset for it.
export function knownToolServer(
  policy: ToolPolicy,
  name: string,
  grant?: StoredToolRule | null,
) {
  const preset = Object.hasOwn(policy.permissions, name)
    ? policy.permissions[name]
    : undefined;
  if (preset?.server) {
    return preset.server;
  }
  if (!grant) {
    return undefined;
  }
  const servers = Object.keys(policy.servers);
  return servers.length === 1 ? servers[0] : undefined;
}

export type StoredToolRule = Pick<
  typeof grants.$inferSelect,
  "permission" | "action" | "expiresAt"
>;
export function effectiveToolRule(
  view: ToolView,
  { name, server }: { name: string; server: string },
  rule: StoredToolRule | null | undefined,
  at: Date,
) {
  const preset = knownToolServer(view.policy, name);
  if (
    !Object.hasOwn(view.policy.servers, server) ||
    (preset && preset !== server)
  ) {
    return "unavailable";
  }
  if (rule && (!rule.expiresAt || rule.expiresAt > at)) {
    return rule.action;
  }
  return preset
    ? (view.policy.permissions[name]?.defaultPolicy ?? "deny")
    : "deny";
}

export function toolRulesWhere(owner: ToolOwner) {
  return and(
    eq(grants.orgId, owner.orgId),
    eq(grants.userId, owner.userId),
    eq(grants.connectorSlug, owner.slug),
  );
}

export function withToolPermissions(
  detail: Pick<
    PublicConnectorCatalogPermissionDetail,
    "connectorSlug" | "label" | "icon"
  >,
  policy: ToolPolicy,
  grantsByName: readonly { name: string }[],
): PublicConnectorCatalogPermissionDetail {
  const presets = eligiblePresets(detail.connectorSlug, policy);
  const permissions = presets.map(([name, tool]) => {
    return {
      name,
      description: tool.description,
    };
  });
  for (const { name } of grantsByName) {
    if (
      name !== UNKNOWN_PERMISSION_GRANT &&
      !Object.hasOwn(policy.permissions, name)
    ) {
      permissions.push({ name, description: undefined });
    }
  }
  const allow = presets
    .filter(([, tool]) => {
      return tool.defaultPolicy === "allow";
    })
    .map(([name]) => {
      return name;
    });
  // Grouped editors render only names in the category map. Personal tools
  // and presets without a category must remain visible alongside named groups.
  const categories = new Map<string, string>();
  for (const [name, tool] of presets) {
    if (tool.category) {
      categories.set(name, tool.category);
    }
  }
  if (categories.size) {
    for (const { name } of permissions) {
      if (!categories.has(name)) {
        categories.set(name, "Other");
      }
    }
  }
  return {
    ...detail,
    ...(!policy.http ? { supportsUnknownEndpoints: false } : {}),
    permissionCount: permissions.length,
    permissions,
    categories: categories.size
      ? {
          categories: Object.fromEntries(categories),
          displayOrder: [
            ...new Set([
              ...(policy.http?.categories?.displayOrder ?? []),
              ...categories.values(),
            ]),
          ],
        }
      : null,
    defaultPolicy: {
      permissionDefault: "deny",
      unknownPolicy: policy.http?.defaultUnknownPolicy ?? "deny",
      permissionOverrides: { allow },
    },
  };
}

export const personalPermissionCondition = and(
  toolPolicyCondition,
  ne(grants.permission, UNKNOWN_PERMISSION_GRANT),
  sql`not (${connectorCatalogEntries.firewall}->'permissions' ? ${grants.permission})`,
);

// The immutable summary already counts presets. Count only the member's
// additional names, including expired tools that default to denied.
export const personalToolCounts$ = command(
  async (
    { get },
    member: { orgId: string; userId: string },
    hash: string,
    slug?: string,
  ) => {
    const rows = await get(db$)
      .select({ slug: connectorCatalogEntries.slug, total: count() })
      .from(grants)
      .innerJoin(
        connectorCatalogEntries,
        and(
          eq(connectorCatalogEntries.hash, hash),
          eq(connectorCatalogEntries.slug, grants.connectorSlug),
        ),
      )
      .where(
        and(
          eq(grants.orgId, member.orgId),
          eq(grants.userId, member.userId),
          slug === undefined ? undefined : eq(grants.connectorSlug, slug),
          personalPermissionCondition,
        ),
      )
      .groupBy(connectorCatalogEntries.slug);
    return new Map(
      rows.map(({ slug, total }) => {
        return [slug, total];
      }),
    );
  },
);
