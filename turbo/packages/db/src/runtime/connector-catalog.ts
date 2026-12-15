import {
  check,
  integer,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import { sql } from "drizzle-orm";
import { connectorCatalogColumns } from "../columns/connector-catalog";

export const connectorCatalogVersions = pgTable("connector_catalog_versions", {
  hash: text("hash").primaryKey(),
  // A legacy, already inactive generation has no known creation time.
  createdAt: timestamp("created_at").defaultNow(),
  retiredAt: timestamp("retired_at"),
});

// One pointer row per artifact schema version. The pointer only moves after
// every entry of its generation exists; the hash is the generation identity.
export const connectorCatalog = pgTable("connector_catalog", {
  schemaVersion: integer("schema_version").primaryKey(),
  hash: text("hash").notNull(),
  // Older deployments still publish only hash. Their writes must remain valid.
  pinnedHash: text("pin_hash").references(() => {
    return connectorCatalogVersions.hash;
  }),
  catalogVersion: text("catalog_version"),
  baselineHash: text("baseline_hash"),
  rollout: text("rollout").$type<"staged" | "serving" | "paused" | "active">(),
  revision: uuid("revision"),
});

// The owner is the member and slug, even when several accounts share a policy.
export const connectorToolRoutes = pgTable(
  "connector_tool_routes",
  {
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    slug: text("slug").notNull(),
    mode: text("mode").$type<"http" | "tools">().notNull(),
    catalogHash: text("catalog_hash").notNull(),
    binding: text("binding").notNull(),
    generation: uuid("generation").defaultRandom().notNull(),
    revision: uuid("revision").defaultRandom().notNull(),
  },
  (t) => {
    return [
      primaryKey({ columns: [t.orgId, t.userId, t.slug] }),
      check("connector_tool_routes_mode", sql`${t.mode} IN ('http','tools')`),
    ];
  },
);

// Receipts contain no credentials or tool arguments.
export const connectorCatalogChanges = pgTable("connector_catalog_changes", {
  id: uuid("id").primaryKey(),
  createdAt: timestamp("created_at").defaultNow().notNull(),
  action: text("action").notNull(),
  catalogHash: text("catalog_hash").notNull(),
  baselineHash: text("baseline_hash").notNull(),
  evidence: text("evidence").notNull(),
  groupId: text("group_id"),
});

export const connectorCatalogEntries = pgTable(
  "connector_catalog_entries",
  connectorCatalogColumns(),
  (table) => {
    return [
      primaryKey({ columns: [table.hash, table.slug] }),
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
