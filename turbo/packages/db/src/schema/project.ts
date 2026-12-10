import { sql } from "drizzle-orm";
import {
  boolean,
  check,
  index,
  integer,
  jsonb,
  pgTable,
  text,
  timestamp,
  unique,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";
import type { WorkspaceSkillsColumn } from "@okouai/db/jsonb-contracts/workspace";
import { computerUseHosts } from "./computer-use-host";

/** Private project identity. Thread membership remains on chat_threads. */
export const projects = pgTable(
  "projects",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    name: text("name").notNull(),
    sortOrder: text("sort_order"),
    archived: boolean("archived").default(false).notNull(),
    lastArchivedAt: timestamp("last_archived_at"),
    /** Immutable local Desktop host + folder binding set only at creation. */
    connectionId: uuid("connection_id").references(() => {
      return computerUseHosts.id;
    }),
    path: text("path"),
    /** Desktop-synced workspace skills (omitted from project event sourcing). */
    skills: jsonb("skills")
      .$type<WorkspaceSkillsColumn>()
      .default([])
      .notNull(),
    skillsHash: text("skills_hash"),
    skillsRevision: integer("skills_revision").default(0).notNull(),
    skillsSyncedAt: timestamp("skills_synced_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      unique("projects_id_user_unique").on(table.id, table.userId),
      index("projects_user_org_created_idx").on(
        table.userId,
        table.orgId,
        table.createdAt,
        table.id,
      ),
      check(
        "projects_local_folder_pair_check",
        sql`(${table.connectionId} IS NULL AND ${table.path} IS NULL) OR (${table.connectionId} IS NOT NULL AND ${table.path} IS NOT NULL AND char_length(${table.path}) > 0)`,
      ),
      uniqueIndex("uq_projects_org_user_connection_path")
        .on(table.orgId, table.userId, table.connectionId, table.path)
        .where(sql`${table.connectionId} IS NOT NULL`),
      index("idx_projects_connection_active")
        .on(table.connectionId)
        .where(
          sql`${table.connectionId} IS NOT NULL AND ${table.archived} = false`,
        ),
    ];
  },
);
