import { sql } from "drizzle-orm";
import {
  check,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import { computerUseHosts } from "./computer-use-host";

// The registration owns the organization and member. Grants never outlive it.
export const remoteServiceGrants = pgTable(
  "remote_service_grants",
  {
    connectionId: uuid("connection_id")
      .notNull()
      .references(
        () => {
          return computerUseHosts.id;
        },
        { onDelete: "cascade" },
      ),
    service: text("service")
      .$type<"exec" | "fs" | "forward" | "desktop" | "resources">()
      .notNull(),
    action: text("action").$type<"allow" | "deny" | "ask">().notNull(),
    expiresAt: timestamp("expires_at"),
  },
  (t) => {
    return [
      primaryKey({ columns: [t.connectionId, t.service] }),
      check(
        "remote_service_grants_service",
        sql`${t.service} IN ('exec','fs','forward','desktop','resources')`,
      ),
      check(
        "remote_service_grants_action",
        sql`${t.action} IN ('allow','deny','ask')`,
      ),
      check(
        "remote_service_grants_expiry",
        sql`${t.action} = 'allow' OR ${t.expiresAt} IS NULL`,
      ),
    ];
  },
);
