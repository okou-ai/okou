import { sql } from "drizzle-orm";
import {
  bigint,
  boolean,
  check,
  index,
  pgTable,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

// Retain disabled bindings so an older in-flight register cannot undo sign-out.
export const androidPushRegistrations = pgTable(
  "android_push_registrations",
  {
    installationId: uuid("installation_id").primaryKey(),
    revision: bigint("revision", { mode: "number" }).notNull(),
    userId: text("user_id").notNull(),
    sessionId: text("session_id").notNull(),
    fcmToken: text("fcm_token").notNull(),
    applicationId: text("application_id", {
      enum: ["ai.okou.android", "ai.okou.android.debug"],
    }).notNull(),
    enabled: boolean("enabled").notNull().default(true),
    updatedAt: timestamp("updated_at").notNull().defaultNow(),
  },
  (table) => {
    return [
      index("idx_android_push_registrations_user").on(table.userId),
      check(
        "android_push_registrations_application_id_check",
        sql`${table.applicationId} IN ('ai.okou.android', 'ai.okou.android.debug')`,
      ),
    ];
  },
);
