import { index, pgTable, text, timestamp, uuid } from "drizzle-orm/pg-core";

/**
 * The tasks Live Activity an iOS installation shows. An installation runs at
 * most one: a newer activity replaces the row. Updates cover only the chats
 * sent from the installation while the activity runs (`threadIds`).
 */
export const iosLiveActivities = pgTable(
  "ios_live_activities",
  {
    installationId: uuid("installation_id").primaryKey(),
    activityId: text("activity_id").notNull(),
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    sessionId: text("session_id").notNull(),
    pushToken: text("push_token").notNull(),
    environment: text("environment", {
      enum: ["production", "sandbox"],
    }).notNull(),
    threadIds: uuid("thread_ids").array().notNull(),
    startedAt: timestamp("started_at").notNull(),
    endedAt: timestamp("ended_at"),
    // The last content pushed and when, so an unchanged rebuild sends nothing.
    contentDigest: text("content_digest"),
    pushedAt: timestamp("pushed_at"),
    updatedAt: timestamp("updated_at").notNull().defaultNow(),
  },
  (table) => {
    return [
      index("idx_ios_live_activities_user_org").on(table.userId, table.orgId),
    ];
  },
);
