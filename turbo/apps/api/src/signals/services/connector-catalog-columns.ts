import { catalogMcpSchema } from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import { toolPolicyCondition } from "./connector-tool-route";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import {
  networkFirewallSchema,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
  connectorCatalogArtifactConnectorSchema,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import type {
  CatalogEntry,
  NetworkFirewall,
  ConnectorCatalogPermissionSummary,
} from "@okouai/connectors/connector-catalog/entry-columns";
import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import { asc, eq, sql } from "drizzle-orm";
import { object, string, type infer as Infer } from "zod";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";

// Narrow projections share the required column contract with the writer.
const entry = connectorCatalogEntries;
export const currentCatalogSchema = eq(
  connectorCatalog.schemaVersion,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
);

const { slug, authMethods, label } =
  connectorCatalogArtifactConnectorSchema.shape;
export const runCatalogEntrySchema = object({
  slug,
  authMethods,
  mcp: catalogMcpSchema.nullable(),
  label,
  firewall: networkFirewallSchema,
  skillSourceVersionId: string().nullable(),
});

export const nullableHttpFirewallSchema = networkFirewallSchema.nullable();
const httpFirewall = sql`case when ${toolPolicyCondition}
  then ${entry.firewall}->'http' else ${entry.firewall} end`.mapWith(
  zodDriverValueDecoder(networkFirewallSchema),
);

export const connectorCatalogCompatibilityColumns = Object.freeze({
  slug: entry.slug,
  authMethods: entry.authMethods,
  mcp: entry.mcp,
});

const metadataColumns = Object.freeze({
  ...connectorCatalogCompatibilityColumns,
  label: entry.label,
  description: entry.description,
  category: entry.category,
  icon: entry.icon,
  tags: entry.tags,
  generation: entry.generation,
});

export const connectorCatalogDisplayColumns = Object.freeze({
  ...metadataColumns,
  permissionSummary: entry.permissionSummary,
});

const catalogSearchColumns = Object.freeze({
  ...connectorCatalogCompatibilityColumns,
  label: entry.label,
  description: entry.description,
});

export const connectorCatalogSkillSourceVersionId =
  sql`CASE WHEN ${entry.skill}->>'kind' = 'bundled'
  THEN ${entry.skill}->>'versionId' END`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );
const skillSourceVersionId = connectorCatalogSkillSourceVersionId.as(
  "skill_source_version_id",
);

export const connectorCatalogRuntimeColumns = Object.freeze({
  ...metadataColumns,
  skillSourceVersionId,
  firewall: httpFirewall,
});

export const connectorCatalogExecutionColumns = Object.freeze({
  ...connectorCatalogCompatibilityColumns,
  label: entry.label,
  firewall: httpFirewall,
  skillSourceVersionId,
});

export const connectorCatalogSkillPublicationColumns = Object.freeze({
  bundle: entry.skillContentBundle,
  sourceVersionId: entry.skillContentBundleSourceVersionId,
});

export function hasPreparedConnectorCatalogSkill(
  sourceVersionId: string | null,
  publication: {
    readonly bundle: ContentBundle | null;
    readonly sourceVersionId: string | null;
  } | null,
): boolean {
  // A bundled Skill can be backfilled at the same hash. Only cache the
  // immutable reference after its publication is bound to that version.
  return (
    sourceVersionId === null ||
    (publication !== null &&
      publication.bundle !== null &&
      publication.sourceVersionId === sourceVersionId)
  );
}

export type ConnectorCatalogResolutionConnector = Omit<
  CatalogEntry,
  "skill" | "firewall"
> & {
  readonly skillSourceVersionId: string | null;
  readonly firewall: NetworkFirewall;
};

export type ConnectorCatalogExecutionConnector = Infer<
  typeof runCatalogEntrySchema
>;

// Catalog-wide diagnostics and change detection do not consume display copy or skills.
const catalogRuntimeColumns = Object.freeze({
  ...connectorCatalogCompatibilityColumns,
  label: entry.label,
  firewall: httpFirewall,
});

export function acceptedCatalogIdentityReadPlan() {
  return {
    columns: {
      schemaVersion: connectorCatalog.schemaVersion,
      hash: connectorCatalog.hash,
    },
    condition: currentCatalogSchema,
  };
}

export function acceptedCatalogEntriesReadPlan(catalogDigest: string) {
  return {
    displayColumns: connectorCatalogDisplayColumns,
    searchColumns: catalogSearchColumns,
    runtimeColumns: catalogRuntimeColumns,
    condition: eq(connectorCatalogEntries.hash, catalogDigest),
    orderBy: asc(connectorCatalogEntries.slug),
  };
}

export type ConnectorCatalogRuntimeConnector = Pick<
  ConnectorCatalogResolutionConnector,
  "slug" | "authMethods" | "mcp" | "label" | "firewall"
>;

export type ConnectorCatalogSearchConnector = Pick<
  CatalogEntry,
  "slug" | "authMethods" | "mcp" | "label" | "description"
>;

export type ConnectorCatalogDisplayConnector = Pick<
  CatalogEntry,
  | "slug"
  | "label"
  | "description"
  | "category"
  | "icon"
  | "tags"
  | "generation"
  | "authMethods"
  | "mcp"
> & { readonly permissionSummary: ConnectorCatalogPermissionSummary };
