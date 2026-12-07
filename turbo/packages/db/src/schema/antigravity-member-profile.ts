import { pgTable, text, timestamp, unique, uuid } from "drizzle-orm/pg-core";

// Retired: the legacy dedicated-worker Antigravity pilot was replaced by the
// personal OAuth device-auth flow, and no application code reads or writes this
// table. Keep the physical table until the API releases that still query it
// have drained; follow-up #54777 drops it with a rollback floor.
export const antigravityMemberProfiles = pgTable(
  "antigravity_member_profiles",
  {
    id: uuid("id").primaryKey().defaultRandom(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    machineId: text("machine_id").notNull().unique(),
    expiresAt: timestamp("expires_at", { withTimezone: true }).notNull(),
    confirmedAt: timestamp("confirmed_at", { withTimezone: true }),
  },
  (table) => {
    return [unique().on(table.orgId, table.userId)];
  },
);
