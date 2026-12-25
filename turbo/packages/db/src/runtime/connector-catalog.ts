import {
  check,
  index,
  integer,
  pgTable,
  primaryKey,
  text,
  timestamp,
} from "drizzle-orm/pg-core";
import { sql, type SQLWrapper } from "drizzle-orm";
import { connectorCatalogColumns } from "../columns/connector-catalog";

// Keep the lookup and its expression index identical across catalog generations.
export function connectorEnvironmentNames(authMethods: SQLWrapper) {
  return sql`jsonb_path_query_array(${authMethods}, '$[*].access.envBindings ? (@.type() == "object").keyvalue().key')`;
}

export const connectorCatalogVersions = pgTable("connector_catalog_versions", {
  hash: text("hash").primaryKey(),
  // The creation time can be unknown for an archived release.
  createdAt: timestamp("created_at").defaultNow(),
  retiredAt: timestamp("retired_at"),
});

// One pointer row per artifact schema version. The pointer only moves after
// every entry of its generation exists; the hash is the generation identity.
export const connectorCatalog = pgTable("connector_catalog", {
  schemaVersion: integer("schema_version").primaryKey(),
  hash: text("hash").notNull(),
  // A publication registers its digest before referencing it here.
  pinnedHash: text("pin_hash").references(() => {
    return connectorCatalogVersions.hash;
  }),
  catalogVersion: text("catalog_version"),
});

export const connectorCatalogEntries = pgTable(
  "connector_catalog_entries",
  connectorCatalogColumns(),
  (table) => {
    return [
      primaryKey({ columns: [table.hash, table.slug] }),
      // Bulk publication must not leave a pending list for diagnostics to scan.
      index("connector_catalog_entries_env_names_idx")
        .using("gin", connectorEnvironmentNames(table.authMethods))
        .with({ fastupdate: false })
        .concurrently(),
      check(
        "connector_catalog_entries_skill_content_bundle_check",
        sql`(
          (${table.skillContentBundle} IS NULL AND ${table.skillContentBundleSourceVersionId} IS NULL)
          OR (
            ${table.skillContentBundle} IS NOT NULL
            AND ${table.skillContentBundleSourceVersionId} IS NOT NULL
            AND ${table.skillContentBundleSourceVersionId} ~ '^[0-9a-f]{64}$'
            AND ${table.skill}->>'kind' = 'bundled'
            AND ${table.skill}->>'versionId' = ${table.skillContentBundleSourceVersionId}
            AND jsonb_typeof(${table.skillContentBundle}) = 'object'
            AND ${table.skillContentBundle} ?& ARRAY['sha256', 'archiveBytes']
            AND (${table.skillContentBundle} - 'sha256' - 'archiveBytes') = '{}'::jsonb
            AND jsonb_typeof(${table.skillContentBundle}->'sha256') = 'string'
            AND ${table.skillContentBundle}->>'sha256' ~ '^[0-9a-f]{64}$'
            AND CASE WHEN jsonb_typeof(${table.skillContentBundle}->'archiveBytes') = 'number'
              THEN (${table.skillContentBundle}->>'archiveBytes')::numeric BETWEEN 1 AND 33554432
                AND trunc((${table.skillContentBundle}->>'archiveBytes')::numeric) = (${table.skillContentBundle}->>'archiveBytes')::numeric
                AND ${table.skillContentBundle}->>'archiveBytes' = ${table.skill}->>'archiveSize'
              ELSE false
            END
          )
        ) IS TRUE`,
      ),
    ];
  },
);
