import { sql } from "drizzle-orm";
import {
  bigint,
  boolean,
  check,
  index,
  pgEnum,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";

export const projectEventKind = pgEnum("project_event_kind", [
  "created",
  "renamed",
  "deleted",
  "sort_updated",
]);

/** Sequence reservation and event publication must share one atomic statement. */
export const projectEventSequences = pgTable(
  "project_event_sequences",
  {
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    lastSeqId: bigint("last_seq_id", { mode: "number" }).default(0).notNull(),
  },
  (table) => {
    return [primaryKey({ columns: [table.userId, table.orgId] })];
  },
);

/** No Project FK: deletion tombstones must outlive the identity row. */
export const projectEvents = pgTable(
  "project_events",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    seqId: bigint("seq_id", { mode: "number" }).notNull(),
    projectId: uuid("project_id").notNull(),
    kind: projectEventKind("kind").notNull(),
    name: text("name"),
    sortOrder: text("sort_order"),
    archived: boolean("archived"),
    lastArchivedAt: timestamp("last_archived_at"),
    connectionId: uuid("connection_id"),
    path: text("path"),
    reorderTargetId: uuid("reorder_target_id"),
    reorderSide: text("reorder_side"),
    fromThreadId: uuid("from_thread_id"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("project_events_user_org_seq_unique").on(
        table.userId,
        table.orgId,
        table.seqId,
      ),
      index("project_events_project_idx").on(table.projectId),
      check(
        "project_events_local_folder_pair_check",
        sql`(${table.connectionId} IS NULL AND ${table.path} IS NULL) OR (${table.connectionId} IS NOT NULL AND ${table.path} IS NOT NULL AND char_length(${table.path}) > 0)`,
      ),
    ];
  },
);
