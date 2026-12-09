import { sql } from "drizzle-orm";
import {
  check,
  index,
  integer,
  jsonb,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";
import type { WorkspaceSkillsColumn } from "@okouai/db/jsonb-contracts/workspace";
import { computerUseHosts } from "./computer-use-host";

export const workspaces = pgTable(
  "workspaces",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    connectionId: uuid("connection_id")
      .references(
        () => {
          return computerUseHosts.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    path: text("path").notNull(),
    name: text("name").notNull(),
    skills: jsonb("skills")
      .$type<WorkspaceSkillsColumn>()
      .default([])
      .notNull(),
    skillsHash: text("skills_hash"),
    skillsRevision: integer("skills_revision").default(0).notNull(),
    skillsSyncedAt: timestamp("skills_synced_at"),
    lastUsedAt: timestamp("last_used_at").defaultNow().notNull(),
    archivedAt: timestamp("archived_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("uq_workspaces_org_user_connection_path").on(
        table.orgId,
        table.userId,
        table.connectionId,
        table.path,
      ),
      index("idx_workspaces_user_active_last_used")
        .on(table.orgId, table.userId, table.lastUsedAt.desc(), table.id.desc())
        .where(sql`${table.archivedAt} IS NULL`),
      index("idx_workspaces_connection_active")
        .on(table.connectionId)
        .where(sql`${table.archivedAt} IS NULL`),
      check(
        "workspaces_path_non_empty_check",
        sql`char_length(${table.path}) > 0`,
      ),
      check(
        "workspaces_name_non_empty_check",
        sql`char_length(${table.name}) > 0`,
      ),
    ];
  },
);
