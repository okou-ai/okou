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
import type { ArtifactDirectoryRow } from "../jsonb-contracts/artifact";

const scope = () => {
  return {
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
  };
};

export const artifactEventSequences = pgTable(
  "artifact_event_sequences",
  {
    ...scope(),
    lastSeqId: bigint("last_seq_id", { mode: "number" }).notNull(),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId] })];
  },
);

// A null row is a tombstone. No FK to artifacts: a hard delete must replay.
export const artifactEvents = pgTable(
  "artifact_events",
  {
    ...scope(),
    seqId: bigint("seq_id", { mode: "number" }).notNull(),
    artifactId: uuid("artifact_id").notNull(),
    payload: jsonb("payload").$type<ArtifactDirectoryRow>(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (t) => {
    return [
      primaryKey({ columns: [t.userId, t.orgId, t.seqId] }),
      index("artifact_events_expiry").on(t.createdAt),
    ];
  },
);

export const artifactSnapshots = pgTable(
  "artifact_snapshots",
  {
    ...scope(),
    throughSeq: bigint("through_seq", { mode: "number" }).notNull(),
    objectKey: text("object_key").notNull(),
    contentDigest: text("content_digest").notNull(),
  },
  (t) => {
    return [
      primaryKey({ columns: [t.userId, t.orgId] }),
      index("artifact_snapshots_object").on(t.objectKey),
    ];
  },
);
