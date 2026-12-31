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
import type { UserArtifactSnapshot } from "../jsonb-contracts/artifact";

function scope() {
  return { userId: text("user_id").notNull(), orgId: text("org_id").notNull() };
}

export const userArtifactEventSequences = pgTable(
  "user_artifact_event_sequences",
  {
    ...scope(),
    lastSeqId: bigint("last_seq_id", { mode: "number" }).notNull(),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId] })];
  },
);

// A null favoritedAt removes the relation. The target may no longer exist.
export const userArtifactEvents = pgTable(
  "user_artifact_events",
  {
    ...scope(),
    seqId: bigint("seq_id", { mode: "number" }).notNull(),
    artifactId: uuid("artifact_id").notNull(),
    favoritedAt: timestamp("favorited_at"),
    createdAt: timestamp("created_at").notNull(),
  },
  (t) => {
    return [
      primaryKey({ columns: [t.userId, t.orgId, t.seqId] }),
      index("user_artifact_events_expiry").on(t.createdAt),
    ];
  },
);

export const userArtifactSnapshots = pgTable(
  "user_artifact_snapshots",
  {
    ...scope(),
    throughSeq: bigint("through_seq", { mode: "number" }).notNull(),
    rows: jsonb("rows").$type<UserArtifactSnapshot>().notNull(),
  },
  (t) => {
    return [primaryKey({ columns: [t.userId, t.orgId] })];
  },
);
