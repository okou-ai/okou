import { phoneUseColumns } from "../columns/phone-use";
import { sql } from "drizzle-orm";
import {
  index,
  integer,
  jsonb,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";
import type { PhoneUseObject } from "../jsonb-contracts/phone-use";

export const phoneUseDevices = pgTable(
  "phone_use_devices",
  phoneUseColumns(),
  (table) => {
    return [
      uniqueIndex("phone_use_device_installation").on(
        table.orgId,
        table.userId,
        table.installationId,
      ),
    ];
  },
);
export const phoneUseOperations = pgTable(
  "phone_use_operations",
  {
    id: uuid("id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    runId: uuid("run_id").notNull(),
    grantId: uuid("grant_id").notNull(),
    deviceId: uuid("device_id")
      .notNull()
      .references(
        () => {
          return phoneUseDevices.id;
        },
        { onDelete: "cascade" },
      ),
    action: jsonb("action").$type<PhoneUseObject>().notNull(),
    payloadHash: text("payload_hash").notNull(),
    status: text("status").notNull().default("queued"),
    deviceGeneration: integer("device_generation"),
    claimedGeneration: integer("claimed_generation"),
    result: jsonb("result").$type<PhoneUseObject>(),
    error: text("error"),
    screenshotKey: text("screenshot_key"),
    createdAt: timestamp("created_at").notNull().defaultNow(),
    expiresAt: timestamp("expires_at").notNull(),
    completedAt: timestamp("completed_at"),
  },
  (table) => {
    return [
      index("phone_use_operations_device_status").on(
        table.deviceId,
        table.status,
      ),
      uniqueIndex("phone_use_running_operation")
        .on(table.deviceId)
        .where(sql`status = 'running'`),
    ];
  },
);
