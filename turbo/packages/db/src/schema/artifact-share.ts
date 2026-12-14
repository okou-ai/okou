import { sql } from "drizzle-orm";
import type { ArtifactShareRole } from "@okouai/api-contracts/contracts/artifact-access";
import {
  bigint,
  check,
  varchar,
  index,
  pgTable,
  primaryKey,
  uniqueIndex,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import { artifacts } from "./artifact";

/**
 * Unified per-user Artifact sharing grants (`PK (user_id, org_id, artifact_id)`).
 */
export const artifactShares = pgTable(
  "artifact_shares",
  {
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    artifactId: uuid("artifact_id")
      .notNull()
      .references(
        () => {
          return artifacts.id;
        },
        { onDelete: "cascade" },
      ),
    email: text("email").notNull(),
    role: varchar("role", { length: 8 })
      .$type<ArtifactShareRole>()
      .notNull()
      .default("viewer"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      check(
        "artifact_shares_role_check",
        sql`${table.role} IN ('viewer', 'editor')`,
      ),
      primaryKey({
        name: "artifact_shares_pk",
        columns: [table.userId, table.orgId, table.artifactId],
      }),
      index("artifact_shares_artifact_idx").on(table.artifactId),
    ];
  },
);

/** Email invitations remain pending until the recipient verifies that address. */
export const artifactEmailInvitations = pgTable(
  "artifact_email_invitations",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    artifactId: uuid("artifact_id")
      .notNull()
      .references(
        () => {
          return artifacts.id;
        },
        { onDelete: "cascade" },
      ),
    email: text("email").notNull(),
    role: varchar("role", { length: 8 })
      .$type<ArtifactShareRole>()
      .notNull()
      .default("viewer"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("artifact_email_invitations_artifact_email_idx").on(
        table.artifactId,
        table.email,
      ),
      check(
        "artifact_email_invitations_role_check",
        sql`${table.role} IN ('viewer', 'editor')`,
      ),
      check(
        "artifact_email_invitations_email_check",
        sql`${table.email} = lower(btrim(${table.email})) AND length(${table.email}) > 0`,
      ),
    ];
  },
);

/** Public link discovery is scoped to the library where the recipient opened it. */
export const artifactEditorVisits = pgTable(
  "artifact_editor_visits",
  {
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    artifactId: uuid("artifact_id")
      .notNull()
      .references(
        () => {
          return artifacts.id;
        },
        { onDelete: "cascade" },
      ),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId, t.artifactId] })];
  },
);

/** A prepared upload can publish only its server-selected artifact and revision. */
export const artifactContentEdits = pgTable(
  "artifact_content_edits",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    artifactId: uuid("artifact_id")
      .notNull()
      .references(
        () => {
          return artifacts.id;
        },
        { onDelete: "cascade" },
      ),
    editorUserId: text("editor_user_id"),
    baseRevision: uuid("base_revision").notNull(),
    targetId: uuid("target_id").notNull(),
    sizeBytes: bigint("size_bytes", { mode: "number" }).notNull(),
    checksum: text("checksum"),
    committedAt: timestamp("committed_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (t) => {
    return [index("artifact_content_edits_artifact_idx").on(t.artifactId)];
  },
);
