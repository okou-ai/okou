import type {
  CatalogEntry,
  ConnectorCatalogPermissionSummary,
} from "@okouai/connectors/connector-catalog/entry-columns";

// The sync writer prepares runtime projections once per immutable generation.
// Readers neither recompile publisher semantics nor recompute content hashes.
// Application-owned permission summaries are derived when preparing entries.
export type ImmutableConnectorCatalogIcon = CatalogEntry["icon"];
export type ImmutableConnectorCatalogAuthMethods = CatalogEntry["authMethods"];
export type ImmutableConnectorCatalogMcp = NonNullable<CatalogEntry["mcp"]>;
export type ImmutableConnectorCatalogSkill = CatalogEntry["skill"];
export type ImmutableConnectorCatalogFirewall = CatalogEntry["firewall"];
export type ImmutableConnectorCatalogPermissionSummary =
  ConnectorCatalogPermissionSummary;
