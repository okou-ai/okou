import { sql } from "drizzle-orm";
import {
  boolean,
  check,
  integer,
  pgTable,
  primaryKey,
  text,
  uuid,
} from "drizzle-orm/pg-core";

// Match okou-relay's scope grammar. A scope may cover several independent nodes.
const scopePattern = sql`'^[a-z0-9][a-z0-9_-]{0,63}$'`;

export const irohRelayNodes = pgTable(
  "iroh_relay_nodes",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    hostname: text("hostname").notNull().unique(),
    scope: text("scope").notNull(),
    enabled: boolean("enabled").notNull().default(false),
    priority: integer("priority").notNull().default(0),
  },
  (t) => {
    return [
      check("iroh_relay_nodes_scope", sql`${t.scope} ~ ${scopePattern}`),
      check(
        "iroh_relay_nodes_hostname",
        sql`length(${t.hostname}) <= 253
          AND ${t.hostname} ~ '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?[.])+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$'
          AND ${t.hostname} !~ '(^|[.])(iroh[.](link|network)|n0[.](computer|network))$'`,
      ),
    ];
  },
);

export const orgIrohRelayScopes = pgTable(
  "org_iroh_relay_scopes",
  {
    orgId: text("org_id").notNull(),
    scope: text("scope").notNull(),
  },
  (t) => {
    return [
      primaryKey({ columns: [t.orgId, t.scope] }),
      check("org_iroh_relay_scopes_scope", sql`${t.scope} ~ ${scopePattern}`),
    ];
  },
);
