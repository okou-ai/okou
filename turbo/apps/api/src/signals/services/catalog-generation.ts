import { connectorCatalog } from "@okouai/db/runtime/connector-catalog";
import { eq, sql } from "drizzle-orm";
import { SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { CATALOG_V5 } from "@okouai/connectors/connector-catalog/artifacts/v5";

// #56599 removes the v4 branch once all readers and rollback targets use v5.
// A paused catalog must keep serving v5. Reverting to v4 could restore raw access.
export function servingCatalogCondition() {
  return eq(
    connectorCatalog.schemaVersion,
    sql`coalesce((select v.schema_version from ${connectorCatalog} v
    where v.schema_version = ${CATALOG_V5} and v.rollout in ('serving','active','paused')), ${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}::integer)`,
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
