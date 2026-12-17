import { readCatalogEntry } from "@okouai/connectors/connector-catalog/entry-columns";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import { asc } from "drizzle-orm";
import { toolRulesWhere } from "./connector-tool-policy";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { connectorCatalogRuntimeColumns } from "./connector-catalog-columns";
import { computed, type Computed } from "ccstate";
import { db$ } from "../external/db";
import type { ConnectorFeatureStates } from "./connector-catalog-feature-states";
import {
  ExternalConnectorCatalogUnavailableError,
  publicConnectorCatalogPermissionDetailFromSource,
} from "./connector-catalog-external-reader.service";
import {
  connectorCatalogCurrentWhere,
  connectorCatalogSlugJoin,
  connectorCatalogSlugSourceFromRows,
} from "./connector-catalog-slug-source.service";

export function isConnectorCatalogUnavailableError(error: unknown): boolean {
  return error instanceof ExternalConnectorCatalogUnavailableError;
}

export function publicConnectorCatalogPermissionDetail(
  scope$: Computed<
    Promise<{
      readonly orgId: string;
      readonly userId: string;
      readonly connectorSlug: ConnectorSlug;
      readonly featureStates: ConnectorFeatureStates;
    }>
  >,
) {
  return computed(async (get) => {
    const args = await get(scope$);
    const db = get(db$);
    const rows = await db
      .select({
        current: {
          schemaVersion: connectorCatalog.schemaVersion,
          hash: connectorCatalog.hash,
        },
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
        connectorCatalogSlugJoin([args.connectorSlug]),
      )
      .where(connectorCatalogCurrentWhere());
    const catalog = connectorCatalogSlugSourceFromRows(
      rows.map((row) => {
        if (row.entry === null) {
          return { current: row.current, entry: null };
        }
        return {
          current: row.current,
          entry: readCatalogEntry(row.entry),
        };
      }),
      [args.connectorSlug],
    );
    // Resolve policy and display metadata from the same immutable entry.
    // Only tool policies need the member's previously approved names.
    const grantsByName =
      catalog.connectors[0]?.firewall.kind === "mcp"
        ? await db
            .select({ name: grants.permission })
            .from(grants)
            .where(toolRulesWhere({ ...args, slug: args.connectorSlug }))
            .orderBy(asc(grants.permission))
        : [];
    return publicConnectorCatalogPermissionDetailFromSource({
      ...args,
      catalog,
      grantsByName,
    });
  });
}
