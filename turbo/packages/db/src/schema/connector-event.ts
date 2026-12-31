import {
  bigint,
  index,
  jsonb,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import type {
  AccountRow,
  AccountSnapshot,
  PermissionRow,
  PermissionSnapshot,
} from "../jsonb-contracts/connector-sync";

function member() {
  return { userId: text("user_id").notNull(), orgId: text("org_id").notNull() };
}

export const connectorEventSequences = pgTable(
  "connector_event_sequences",
  {
    ...member(),
    lastSeqId: bigint("last_seq_id", { mode: "number" }).notNull(),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId] })];
  },
);

export const connectorEvents = pgTable(
  "connector_events",
  {
    ...member(),
    seqId: bigint("seq_id", { mode: "number" }).notNull(),
    rowId: uuid("row_id").notNull(),
    payload: jsonb("payload").$type<AccountRow>(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (t) => {
    return [
      primaryKey({ columns: [t.userId, t.orgId, t.seqId] }),
      index("connector_events_pending").on(t.createdAt),
    ];
  },
);

export const connectorSnapshots = pgTable(
  "connector_snapshots",
  {
    ...member(),
    throughSeq: bigint("through_seq", { mode: "number" }).notNull(),
    rows: jsonb("rows").$type<AccountSnapshot>().notNull(),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId] })];
  },
);

export const connectorPermissionEventSequences = pgTable(
  "connector_permission_event_sequences",
  {
    ...member(),
    lastSeqId: bigint("last_seq_id", { mode: "number" }).notNull(),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId] })];
  },
);

export const connectorPermissionEvents = pgTable(
  "connector_permission_events",
  {
    ...member(),
    seqId: bigint("seq_id", { mode: "number" }).notNull(),
    rowId: uuid("row_id").notNull(),
    payload: jsonb("payload").$type<PermissionRow>(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (t) => {
    return [
      primaryKey({ columns: [t.userId, t.orgId, t.seqId] }),
      index("connector_permission_events_pending").on(t.createdAt),
    ];
  },
);

export const connectorPermissionSnapshots = pgTable(
  "connector_permission_snapshots",
  {
    ...member(),
    throughSeq: bigint("through_seq", { mode: "number" }).notNull(),
    rows: jsonb("rows").$type<PermissionSnapshot>().notNull(),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId] })];
  },
);
