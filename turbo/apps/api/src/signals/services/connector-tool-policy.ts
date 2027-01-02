import {
  UNKNOWN_PERMISSION_GRANT,
  type FirewallPolicy,
} from "@okouai/connectors/firewall-types";
import { command } from "ccstate";
import { eq, ne, and, count, inArray, sql } from "drizzle-orm";
import { connectorCatalogEntries } from "@okouai/db/runtime/connector-catalog";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import {
  eligiblePresets,
  productAllowsTool,
  toolNameSchema,
  type ToolPolicy,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import type { PublicConnectorCatalogPermissionDetail } from "@okouai/api-contracts/contracts/connector-catalog";
import { db$ } from "../external/db";
import { toolPolicyCondition, type ToolOwner } from "./connector-tool-route";

export function isGmailConnector(slug: string) {
  return slug === "gmail" || slug === "google-gmail-mcp";
}

// Gmail update_draft replaces the entire attachment set even for a body-only
// edit. The generic runner cannot prove that all original bytes are present.
export function needsGmailAttachmentCheck(slug: string, name: string) {
  return slug === "gmail" && name === "update_draft";
}

// Gmail MCP requires a new member decision on each move to Trash.
// This changes only a listed tool's default, never a member's override.
export function isGmailTrashTool(slug: string, name: string) {
  return (
    slug === "google-gmail-mcp" &&
    (name === "trash_message" || name === "trash_thread")
  );
}

// Defaults are per server. Only explicit member grants are shared across routes.
export function allowedMcpTools(
  slug: string,
  defaults: FirewallPolicy["policies"],
  overrides?: FirewallPolicy["policies"],
  remediation = false,
): string[] {
  return Object.entries({ ...defaults, ...overrides })
    .filter(([name, action]) => {
      return (
        (action === "allow" ||
          (remediation &&
            isGmailTrashTool(slug, name) &&
            overrides?.[name] === undefined)) &&
        toolNameSchema.safeParse(name).success &&
        productAllowsTool(slug, name) &&
        !(remediation && needsGmailAttachmentCheck(slug, name))
      );
    })
    .map(([name]) => {
      return name;
    })
    .sort();
}

export type StoredToolRule = Pick<
  typeof grants.$inferSelect,
  "permission" | "action" | "expiresAt"
>;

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
  hasHttp: boolean,
  remediation: boolean,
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
    .filter(([name, tool]) => {
      return (
        tool.defaultPolicy === "allow" ||
        (remediation &&
          tool.servers &&
          isGmailTrashTool(detail.connectorSlug, name))
      );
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
    ...(!hasHttp ? { supportsUnknownEndpoints: false } : {}),
    permissionCount: permissions.length,
    permissions,
    categories: categories.size
      ? {
          categories: Object.fromEntries(categories),
          displayOrder: [
            ...new Set([
              ...(policy.http.categories?.displayOrder ?? []),
              ...categories.values(),
            ]),
          ],
        }
      : null,
    defaultPolicy: {
      permissionDefault: "deny",
      unknownPolicy: hasHttp ? policy.http.defaultUnknownPolicy : "deny",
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
    slug?: string | readonly string[],
  ) => {
    const slugCondition =
      slug === undefined
        ? undefined
        : typeof slug === "string"
          ? eq(grants.connectorSlug, slug)
          : inArray(grants.connectorSlug, [...slug]);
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
          slugCondition,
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

export function withPersonalTools<
  T extends {
    readonly slug: string;
    readonly permissionSummary: {
      readonly hasPermissions: boolean;
      readonly permissionCount: number;
    };
  },
>(entry: T, counts: ReadonlyMap<string, number>): T {
  const extra = counts.get(entry.slug);
  if (!extra) {
    return entry;
  }
  const { permissionSummary } = entry;
  return {
    ...entry,
    permissionSummary: {
      ...permissionSummary,
      hasPermissions: true,
      permissionCount: permissionSummary.permissionCount + extra,
    },
  };
}

// Filters, vacation responders and draft wrappers can cause delivery without
// a send tool. Restrict action fields, including nested rules and batches.
export function permitsToolArguments(
  slug: string,
  input: Record<string, unknown>,
): boolean {
  if (!isGmailConnector(slug)) {
    return true;
  }
  const todo: unknown[] = [input];
  while (todo.length) {
    const value = todo.pop();
    if (!value || typeof value !== "object") {
      continue;
    }
    for (const [key, child] of Object.entries(value)) {
      if (
        /^(?:send(?:_|now|mail|message|draft|as|$)|forward|auto_?reply|vacation|redirect|deliver)/iu.test(
          key,
        ) &&
        child
      ) {
        return false;
      }
      todo.push(child);
    }
  }
  return true;
}
