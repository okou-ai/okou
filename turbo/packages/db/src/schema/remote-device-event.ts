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
  DeviceEventRow,
  DeviceSnapshotRows,
} from "../jsonb-contracts/remote-device";

function scope() {
  return { userId: text("user_id").notNull(), orgId: text("org_id").notNull() };
}

export const remoteDeviceEventSequences = pgTable(
  "remote_device_event_sequences",
  {
    ...scope(),
    lastSeqId: bigint("last_seq_id", { mode: "number" }).notNull(),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId] })];
  },
);

// A null payload removes this id. Deleting the host must preserve its tombstone.
export const remoteDeviceEvents = pgTable(
  "remote_device_events",
  {
    ...scope(),
    seqId: bigint("seq_id", { mode: "number" }).notNull(),
    deviceId: uuid("device_id").notNull(),
    payload: jsonb("payload").$type<DeviceEventRow>(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (t) => {
    return [
      primaryKey({ columns: [t.userId, t.orgId, t.seqId] }),
      index("remote_device_events_latest").on(t.deviceId, t.seqId),
      index("remote_device_events_expiry").on(t.createdAt),
    ];
  },
);

export const remoteDeviceSnapshots = pgTable(
  "remote_device_snapshots",
  {
    ...scope(),
    throughSeq: bigint("through_seq", { mode: "number" }).notNull(),
    rows: jsonb("rows").$type<DeviceSnapshotRows>().notNull(),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId] })];
  },
);
