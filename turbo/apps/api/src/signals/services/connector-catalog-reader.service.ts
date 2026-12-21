import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import { and, asc, eq, inArray } from "drizzle-orm";
import { providerUnavailable } from "../../lib/error";
import { settle } from "../utils";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import {
  currentCatalogSchema,
  catalogIdentityColumns,
  connectorCatalogRuntimeColumns,
} from "./connector-catalog-columns";
import { computed, type Computed } from "ccstate";
import { db$ } from "../external/db";
import type { ConnectorFeatureStates } from "./connector-catalog-feature-states";
import {
  ExternalConnectorCatalogUnavailableError,
  publicConnectorCatalogPermissionDetailsFromSource,
} from "./connector-catalog-external-reader.service";
import {
  connectorCatalogSlugJoin,
  connectorCatalogSlugSourceFromRows,
} from "./connector-catalog-slug-source.service";

export function isConnectorCatalogUnavailableError(error: unknown): boolean {
  return error instanceof ExternalConnectorCatalogUnavailableError;
}

export function connectorCatalogUnavailable() {
  return providerUnavailable("Connector catalog is temporarily unavailable");
}

export async function settleConnectorCatalogRead<T>(
  read: Promise<T>,
  signal: AbortSignal,
): Promise<{ readonly ok: true; readonly value: T } | { readonly ok: false }> {
  const result = await settle(read, signal);
  if (result.ok) {
    return result;
  }
  if (isConnectorCatalogUnavailableError(result.error)) {
    return { ok: false };
  }
  throw result.error;
}

export function publicConnectorCatalogPermissionDetails(
  scope$: Computed<
    Promise<{
      readonly orgId: string;
      readonly userId: string;
      readonly connectorSlugs: readonly ConnectorSlug[];
      readonly featureStates: ConnectorFeatureStates;
    }>
  >,
) {
  return computed(async (get) => {
    const args = await get(scope$);
    if (!args.connectorSlugs.length) {
      return [];
    }
    const db = get(db$);
    const rows = await db
      .select({
        current: catalogIdentityColumns,
        entry: {
          slug: connectorCatalogRuntimeColumns.slug,
          authMethods: connectorCatalogRuntimeColumns.authMethods,
          mcp: connectorCatalogRuntimeColumns.mcp,
          label: connectorCatalogRuntimeColumns.label,
          icon: connectorCatalogRuntimeColumns.icon,
          firewall: connectorCatalogEntries.firewall,
        },
      })
      .from(connectorCatalog)
      .leftJoin(
        connectorCatalogEntries,
        connectorCatalogSlugJoin(args.connectorSlugs),
      )
      .where(currentCatalogSchema);
    const catalog = connectorCatalogSlugSourceFromRows(
      rows,
      args.connectorSlugs,
    );
    // Expired grants still name personal tools that must display as denied.
    const toolSlugs = catalog.connectors.flatMap((entry) => {
      return entry.firewall.kind === "mcp" ? [entry.slug] : [];
    });
    const tools = toolSlugs.length
      ? await db
          .select({ slug: grants.connectorSlug, name: grants.permission })
          .from(grants)
          .where(
            and(
              eq(grants.orgId, args.orgId),
              eq(grants.userId, args.userId),
              inArray(grants.connectorSlug, toolSlugs),
            ),
          )
          .orderBy(asc(grants.permission))
      : [];
    const toolsBySlug = new Map<string, { name: string }[]>();
    for (const tool of tools) {
      if (tool.slug === null) {
        continue;
      }
      const names = toolsBySlug.get(tool.slug) ?? [];
      names.push(tool);
      toolsBySlug.set(tool.slug, names);
    }
    return publicConnectorCatalogPermissionDetailsFromSource({
      featureStates: args.featureStates,
      catalog,
      toolsBySlug,
    });
  });
}
