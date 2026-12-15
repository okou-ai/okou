import { connectorCatalog } from "@okouai/db/runtime/connector-catalog";
import { eq, sql } from "drizzle-orm";
import { SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { CATALOG_V5 } from "@okouai/connectors/connector-catalog/artifacts/v5";

// #56599 removes the v4 branch once all readers and rollback targets use v5.
// Preparing entries never affects readers. Only a published v5 pointer supersedes v4.
export function servingCatalogCondition() {
  return eq(
    connectorCatalog.schemaVersion,
    sql`coalesce((select v.schema_version from ${connectorCatalog} v
    where v.schema_version = ${CATALOG_V5}), ${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}::integer)`,
  );
}
export function supportedCatalogGeneration(
  generation: number | undefined,
): generation is 4 | 5 {
  return (
    generation === SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION ||
    generation === CATALOG_V5
  );
}
