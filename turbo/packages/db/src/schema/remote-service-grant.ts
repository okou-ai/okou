import { sql } from "drizzle-orm";
import {
  check,
  pgTable,
  pgView,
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

// During rolling upgrades the operation grants are the single write store.
// This view is the service read model for ticket and relay admission. No
// backfill can promote partial grants or race an installed client's revoke.
// An absent required operation counts as ask. Expiry is evaluated against
// the request clock by the API, never cached by the database.
export const remoteComputerServices = pgView("remote_computer_services", {
  connectionId: uuid("connection_id").notNull(),
  userId: text("user_id").notNull(),
  service: text("service").$type<"control" | "network">().notNull(),
  action: text("action").$type<"allow" | "deny" | "ask">().notNull(),
  expiresAt: timestamp("expires_at"),
}).with({ securityInvoker: true }).as(sql`
  WITH decisions AS (
    SELECT g.connection_id, h.user_id, g.service AS operation, g.action, g.expires_at,
      h.supported_capabilities @> '["node.resources.v1"]'::jsonb AS resources,
      h.supported_capabilities @> '["node.screen.v2"]'::jsonb AS desktop
    FROM remote_service_grants g JOIN computer_use_hosts h ON h.id = g.connection_id
    UNION ALL
    SELECT connection_id, user_id, service, action, expires_at, false, false
    FROM remote_member_grants
    UNION ALL
    -- Device-wide legacy grants include forwarding but predate resources.
    SELECT h.id, h.user_id, 'forward', 'allow', h.access_expires_at, false, false
    FROM computer_use_hosts h
    WHERE h.access_allowed AND NOT EXISTS (
      SELECT 1 FROM remote_service_grants g WHERE g.connection_id = h.id
    )
  ), applicable AS (
    SELECT *, CASE WHEN operation = 'forward' THEN 'network' ELSE 'control' END AS service
    FROM decisions
    WHERE (operation <> 'desktop' OR desktop) AND (operation <> 'resources' OR resources)
  )
  SELECT connection_id, user_id, service,
    CASE WHEN bool_or(action = 'deny') THEN 'deny'
         WHEN bool_and(action = 'allow') AND count(*) =
           CASE WHEN service = 'network' THEN 1 ELSE 2 + desktop::int + resources::int END
           THEN 'allow'
         ELSE 'ask' END AS action,
    min(expires_at) AS expires_at
  FROM applicable
  GROUP BY connection_id, user_id, service, desktop, resources
`);
