import { command, computed, type Computed } from "ccstate";
import { eq, and, asc, isNotNull, sql } from "drizzle-orm";
import {
  connectorCatalog,
  connectorCatalogEntries,
  connectorToolRoutes,
} from "@okouai/db/runtime/connector-catalog";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import type { ToolPolicy } from "@okouai/connectors/connector-catalog/artifacts/v5";
import type {
  PublicConnectorCatalogPermissionDetail,
  PublicConnectorCatalogPermissionSummary,
} from "@okouai/api-contracts/contracts/connector-catalog";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { db$ } from "../external/db";
import {
  currentBinding,
  routeJoin,
  memberRoute,
  toolRouteSelection,
  workspaceServices,
  type ToolOwner,
  type MemberRoute,
  type ToolView,
} from "./connector-tool-route";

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

function eligiblePresets(slug: string, policy: ToolPolicy) {
  return Object.entries(policy.tools).filter(([name]) => {
    return productAllowsTool(slug, name);
  });
}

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
    if (!owner || !workspaceServices.has(owner.slug)) {
      return { kind: "http" } as const;
    }
    const plan = toolRouteSelection(owner, [owner.slug]);
    const [row] = await get(db$)
      .select(plan.columns)
      .from(connectorCatalog)
      .innerJoin(connectorCatalogEntries, plan.entry)
      .leftJoin(connectorToolRoutes, plan.route)
      .where(plan.where);
    return memberRoute(row);
  });
}

export const currentToolRoute$ = command(
  async ({ get }, owner: ToolOwner): Promise<MemberRoute> => {
    if (!workspaceServices.has(owner.slug)) {
      return { kind: "http" };
    }
    const plan = toolRouteSelection(owner, [owner.slug]);
    const [row] = await get(db$)
      .select(plan.columns)
      .from(connectorCatalog)
      .innerJoin(connectorCatalogEntries, plan.entry)
      .leftJoin(connectorToolRoutes, plan.route)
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
  detail: PublicConnectorCatalogPermissionDetail,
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

// Overlay the requesting member's summary only after the immutable catalog
// cache lookup. Never return a personal name to a different catalog reader.
export const memberToolSummaries$ = command(
  async ({ get }, member: { orgId: string; userId: string }, hash: string) => {
    const rows = await get(db$)
      .select({
        slug: connectorCatalogEntries.slug,
        definition: connectorCatalogEntries.permissionDefinition,
        personal: grants.permission,
        binding: connectorToolRoutes.binding,
        rollout: connectorCatalog.rollout,
        actual:
          sql`coalesce(${currentBinding({ ...member, slug: connectorCatalogEntries.slug })},'')`.mapWith(
            pgTextDecoder,
          ),
      })
      .from(connectorCatalog)
      .innerJoin(
        connectorCatalogEntries,
        eq(connectorCatalogEntries.hash, connectorCatalog.hash),
      )
      .innerJoin(connectorToolRoutes, routeJoin(member))
      .leftJoin(
        grants,
        and(
          eq(grants.orgId, member.orgId),
          eq(grants.userId, member.userId),
          eq(grants.connectorSlug, connectorCatalogEntries.slug),
          eq(grants.toolOrigin, "personal"),
        ),
      )
      .where(
        and(
          eq(connectorCatalog.schemaVersion, 5),
          eq(connectorCatalog.hash, hash),
          eq(connectorToolRoutes.mode, "tools"),
        ),
      );
    const summaries = new Map<
      string,
      PublicConnectorCatalogPermissionSummary
    >();
    for (const {
      slug,
      definition,
      personal,
      binding,
      actual,
      rollout,
    } of rows) {
      if (definition?.kind !== "mcp-tools") {
        continue;
      }
      if (binding !== actual || rollout !== "active") {
        summaries.set(slug, {
          hasPermissions: false,
          permissionCount: 0,
          hasCategories: false,
          hasDefaultPolicyOverrides: false,
        });
        continue;
      }
      let summary = summaries.get(slug);
      if (!summary) {
        const presets = eligiblePresets(slug, definition);
        summary = {
          hasPermissions: presets.length > 0,
          permissionCount: presets.length,
          hasCategories: presets.some(([, tool]) => {
            return Boolean(tool.category);
          }),
          hasDefaultPolicyOverrides: presets.some(([, tool]) => {
            return tool.defaultPolicy === "allow";
          }),
        };
        summaries.set(slug, summary);
      }
      if (personal && !Object.hasOwn(definition.tools, personal)) {
        summary.hasPermissions = true;
        summary.permissionCount++;
      }
    }
    return summaries;
  },
);
