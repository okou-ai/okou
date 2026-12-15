import { command, computed, type Computed } from "ccstate";
import { eq, and, asc, isNotNull, count, sql } from "drizzle-orm";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import { eligiblePresets } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import type { ToolPolicy } from "@okouai/connectors/connector-catalog/artifacts/v5";
import type { PublicConnectorCatalogPermissionDetail } from "@okouai/api-contracts/contracts/connector-catalog";
import { db$ } from "../external/db";
import {
  toolPolicyCondition,
  memberRoute,
  toolRouteSelection,
  type ToolOwner,
  type MemberRoute,
  type ToolView,
} from "./connector-tool-route";

export function presetServer(policy: ToolPolicy, name: string) {
  const preset = Object.hasOwn(policy.tools, name)
    ? policy.tools[name]
    : undefined;
  return (
    preset?.server ??
    (preset && Object.keys(policy.servers).length === 1
      ? Object.keys(policy.servers)[0]
      : undefined)
  );
}
export type StoredToolRule = Pick<
  typeof grants.$inferSelect,
  | "permission"
  | "action"
  | "expiresAt"
  | "toolOrigin"
  | "toolServer"
  | "toolSchema"
>;
export function effectiveToolRule(
  view: ToolView,
  { name, server, schema }: { name: string; server: string; schema: string },
  rules: readonly StoredToolRule[],
  at: Date,
) {
  const preset = presetServer(view.policy, name);
  if (
    !Object.hasOwn(view.policy.servers, server) ||
    (preset && preset !== server)
  ) {
    return "unavailable";
  }
  const rule = rules.find((r) => {
    return r.toolOrigin !== null && r.permission === name;
  });
  if (rule) {
    if (
      rule.toolServer !== server ||
      !rule.toolOrigin ||
      (rule.toolSchema && rule.toolSchema !== schema)
    ) {
      return "unavailable";
    }
    if (!rule.expiresAt || rule.expiresAt > at) {
      return rule.action;
    }
    if (rule.toolOrigin === "personal") {
      return "deny";
    }
  }
  return preset ? (view.policy.tools[name]?.defaultPolicy ?? "deny") : "deny";
}

export function toolRulesWhere(owner: ToolOwner) {
  return and(
    eq(grants.orgId, owner.orgId),
    eq(grants.userId, owner.userId),
    eq(grants.connectorSlug, owner.slug),
    isNotNull(grants.toolOrigin),
  );
}

export function routeForOwner(scope$: Computed<Promise<ToolOwner | null>>) {
  return computed(async (get) => {
    const owner = await get(scope$);
    if (!owner) {
      return { kind: "http" } as const;
    }
    const plan = toolRouteSelection(owner);
    const [row] = await get(db$)
      .select(plan.columns)
      .from(connectorCatalog)
      .innerJoin(connectorCatalogEntries, plan.entry)
      .where(plan.where);
    return memberRoute(row);
  });
}

export const currentToolRoute$ = command(
  async ({ get }, owner: ToolOwner): Promise<MemberRoute> => {
    const plan = toolRouteSelection(owner);
    const [row] = await get(db$)
      .select(plan.columns)
      .from(connectorCatalog)
      .innerJoin(connectorCatalogEntries, plan.entry)
      .where(plan.where);
    return memberRoute(row);
  },
);

export function toolDetail(scope$: Computed<Promise<ToolOwner>>) {
  const view$ = routeForOwner(scope$);
  return computed(async (get) => {
    const view = await get(view$);
    if (view.kind !== "tools") {
      return view;
    }
    const owner = await get(scope$);
    const personal = await get(db$)
      .select({ name: grants.permission })
      .from(grants)
      .where(and(toolRulesWhere(owner), eq(grants.toolOrigin, "personal")))
      .orderBy(asc(grants.permission));
    return { ...view, personal };
  });
}

export function withToolPermissions(
  detail: Pick<
    PublicConnectorCatalogPermissionDetail,
    "connectorSlug" | "label" | "icon"
  >,
  view: ToolView,
  personal: readonly { name: string }[],
): PublicConnectorCatalogPermissionDetail {
  const presets = eligiblePresets(detail.connectorSlug, view.policy);
  const privateNames = new Set(
    personal.map((row) => {
      return row.name;
    }),
  );
  const permissions = presets.map(([name, tool]) => {
    return {
      name,
      description: tool.description,
    };
  });
  for (const name of privateNames) {
    if (!Object.hasOwn(view.policy.tools, name)) {
      permissions.push({ name, description: undefined });
    }
  }
  const allow = presets
    .filter(([name, tool]) => {
      return tool.defaultPolicy === "allow" && !privateNames.has(name);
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
    toolRevision: view.revision,
    permissionCount: permissions.length,
    permissions,
    categories: categories.size
      ? {
          categories: Object.fromEntries(categories),
          displayOrder: [...new Set(categories.values())],
        }
      : null,
    defaultPolicy: {
      permissionDefault: "deny",
      unknownPolicy: "deny",
      permissionOverrides: { allow },
    },
  };
}

// The immutable summary already counts presets. Count only the member's
// additional names, including expired/reset tools that still appear as denied.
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
          eq(grants.toolOrigin, "personal"),
          slug === undefined ? undefined : eq(grants.connectorSlug, slug),
          toolPolicyCondition,
          sql`not (${connectorCatalogEntries.firewall}->'tools' ? ${grants.permission})`,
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
