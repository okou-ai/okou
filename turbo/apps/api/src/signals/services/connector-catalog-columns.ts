import { toolPolicyCondition } from "./connector-tool-route";
import { servingCatalogCondition } from "./catalog-generation";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import {
  catalogHttpFirewallSchema,
  httpFirewallSchema,
  connectorCatalogArtifactConnectorSchema,
  type ConnectorCatalogArtifactConnector,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import type { ConnectorCatalogPermissionSummary } from "@okouai/connectors/connector-catalog/entry-columns";
import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import { asc, eq, sql } from "drizzle-orm";
import {
  discriminatedUnion,
  literal,
  object,
  string,
  type infer as Infer,
} from "zod";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";

// Narrow projections share the required column contract with the writer.
const entry = connectorCatalogEntries;

const { slug, authMethods, label, mcp } =
  connectorCatalogArtifactConnectorSchema.shape;
// Runs need the policy kind, never a tool inventory or the API's server map.
const runFirewall = discriminatedUnion("kind", [
  ...connectorCatalogArtifactConnectorSchema.shape.firewall.options,
  httpFirewallSchema.extend({ hasTools: literal(true).optional() }),
  object({ kind: literal("mcp") }).strict(),
]);
export const runCatalogEntrySchema = object({
  slug,
  authMethods,
  mcp: mcp.unwrap().nullable(),
  label,
  firewall: runFirewall,
  skillSourceVersionId: string().nullable(),
});

export const nullableHttpFirewallSchema = catalogHttpFirewallSchema.nullable();
const httpFirewall = sql`case when ${toolPolicyCondition}
  then coalesce(${entry.firewall}->'http', '{"kind":"none"}'::jsonb) else ${entry.firewall} end`.mapWith(
  zodDriverValueDecoder(catalogHttpFirewallSchema),
);

export const connectorCatalogCompatibilityColumns = Object.freeze({
  slug: entry.slug,
  authMethods: entry.authMethods,
  // v4 and prepared v5 both expose only a direct service endpoint here.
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

// Both catalog formats expose the logical source. Run readers only need this value.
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
  firewall: sql`case when ${toolPolicyCondition}
    then coalesce((${entry.firewall}->'http') || '{"hasTools":true}'::jsonb,
      '{"kind":"mcp"}'::jsonb) else ${entry.firewall} end`.mapWith(
    zodDriverValueDecoder(runFirewall),
  ),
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
  ConnectorCatalogArtifactConnector,
  "skill" | "firewall"
> & {
  readonly skillSourceVersionId: string | null;
  readonly firewall: Infer<typeof catalogHttpFirewallSchema>;
};

export type ConnectorCatalogExecutionConnector = Omit<
  Infer<typeof runCatalogEntrySchema>,
  "mcp"
> &
  Pick<ConnectorCatalogResolutionConnector, "mcp">;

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
    condition: servingCatalogCondition(),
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

type CompatibilityConnector = Pick<
  ConnectorCatalogArtifactConnector,
  "slug" | "authMethods" | "mcp"
>;

export type ConnectorCatalogRuntimeConnector = Pick<
  ConnectorCatalogResolutionConnector,
  "slug" | "authMethods" | "mcp" | "label" | "firewall"
>;

export type ConnectorCatalogSearchConnector = Pick<
  ConnectorCatalogArtifactConnector,
  "slug" | "authMethods" | "mcp" | "label" | "description"
>;

export type ConnectorCatalogDisplayConnector = Pick<
  ConnectorCatalogArtifactConnector,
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

type ColumnRow<T extends CompatibilityConnector> = Omit<T, "mcp"> & {
  readonly mcp: NonNullable<T["mcp"]> | null;
};

export function materializeConnectorCatalogCompatibilityRow(
  row: ColumnRow<CompatibilityConnector>,
): CompatibilityConnector {
  const { mcp, ...fields } = row;
  return { ...fields, ...(mcp === null ? {} : { mcp }) };
}

export function materializeConnectorCatalogDisplayRow(
  row: ColumnRow<ConnectorCatalogDisplayConnector>,
): ConnectorCatalogDisplayConnector {
  const { mcp, ...fields } = row;
  return { ...fields, ...(mcp === null ? {} : { mcp }) };
}

export function materializeConnectorCatalogSearchRow(
  row: ColumnRow<ConnectorCatalogSearchConnector>,
): ConnectorCatalogSearchConnector {
  const { mcp, ...fields } = row;
  return { ...fields, ...(mcp === null ? {} : { mcp }) };
}

export function materializeConnectorCatalogRuntimeRow(
  row: ColumnRow<ConnectorCatalogResolutionConnector>,
): ConnectorCatalogResolutionConnector {
  const { mcp, ...fields } = row;
  return { ...fields, ...(mcp === null ? {} : { mcp }) };
}

export function materializeConnectorCatalogExecutionRow(
  row: ColumnRow<ConnectorCatalogExecutionConnector>,
): ConnectorCatalogExecutionConnector {
  const { mcp, ...fields } = row;
  return { ...fields, ...(mcp === null ? {} : { mcp }) };
}

export function materializeConnectorCatalogRuntimeMetadataRow(
  row: ColumnRow<ConnectorCatalogRuntimeConnector>,
): ConnectorCatalogRuntimeConnector {
  const { mcp, ...fields } = row;
  return { ...fields, ...(mcp === null ? {} : { mcp }) };
}
