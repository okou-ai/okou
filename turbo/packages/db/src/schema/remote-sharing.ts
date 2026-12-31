import { sql } from "drizzle-orm";
import {
  boolean,
  check,
  foreignKey,
  index,
  integer,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import { computerUseHosts } from "./computer-use-host";

// Absence is private. Never treat an empty list as an organization-wide share.
export const remoteShares = pgTable(
  "remote_shares",
  {
    deviceId: uuid("connection_id")
      .primaryKey()
      .references(
        () => {
          return computerUseHosts.id;
        },
        { onDelete: "cascade" },
      ),
    organization: boolean("organization").notNull(),
    members: text("members").array().notNull(),
  },
  (t) => {
    return [
      check(
        "remote_share_audience",
        sql`${t.organization} = (cardinality(${t.members}) = 0)`,
      ),
    ];
  },
);

// Owner policies stay on the registration. A recipient never inherits them.
export const remoteMemberGrants = pgTable(
  "remote_member_grants",
  {
    deviceId: uuid("connection_id").notNull(),
    userId: text("user_id").notNull(),
    service: text("service")
      .$type<"exec" | "fs" | "forward" | "desktop">()
      .notNull(),
    action: text("action").$type<"ask" | "deny" | "allow">().notNull(),
    expiresAt: timestamp("expires_at"),
  },
  (t) => {
    return [
      foreignKey({
        name: "remote_member_grants_share_fk",
        columns: [t.deviceId],
        foreignColumns: [remoteShares.deviceId],
      }).onDelete("cascade"),
      primaryKey({ columns: [t.deviceId, t.userId, t.service] }),
      check(
        "remote_member_service",
        sql`${t.service} IN ('exec','fs','forward','desktop')`,
      ),
      check(
        "remote_member_action",
        sql`${t.action} IN ('allow','deny','ask') AND (${t.action} = 'allow' OR ${t.expiresAt} IS NULL)`,
      ),
    ];
  },
);

// One opaque identity per recipient, including interactive-only users.
// Removing the share invalidates its identities even across a rapid regrant.
export const remoteMemberVersions = pgTable(
  "remote_member_versions",
  {
    deviceId: uuid("connection_id").notNull(),
    userId: text("user_id").notNull(),
    memberId: uuid("member_id").defaultRandom().notNull(),
    control: integer("control").default(0).notNull(),
    network: integer("network").default(0).notNull(),
  },
  (t) => {
    return [
      foreignKey({
        name: "remote_member_versions_share_fk",
        columns: [t.deviceId],
        foreignColumns: [remoteShares.deviceId],
      }).onDelete("cascade"),
      primaryKey({ columns: [t.deviceId, t.userId] }),
    ];
  },
);

// Schema only. The outgoing API can still write this table during promotion.
// Drop it separately once those instances and their rollback window have drained.
export const remotePipes = pgTable(
  "remote_pipes",
  {
    pipeId: text("pipe_id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    ownerId: text("owner_id").notNull(),
    deviceId: uuid("connection_id").notNull(),
    services: text("services").array().notNull(),
    expiresAt: timestamp("expires_at").notNull(),
  },
  (t) => {
    return [
      index("remote_pipes_connection").on(t.deviceId, t.userId),
      index("remote_pipes_member").on(t.orgId, t.userId),
      index("remote_pipes_expiry").on(t.expiresAt),
    ];
  },
);
