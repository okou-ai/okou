import { PUBLIC_DESTINATION_ADDRESS_POLICY } from "@okouai/connectors/public-destination-policy";
import { sql } from "drizzle-orm";
import { check, integer, pgTable, primaryKey, text } from "drizzle-orm/pg-core";
import { irohRelayNodeColumns } from "../columns/iroh-relay";

// Match okou-relay's scope grammar. A scope may cover several independent nodes.
const scopePattern = sql`'^[a-z0-9][a-z0-9_-]{0,63}$'`;

// Subtracting 0.0.0.0 from an inet gives the unsigned IPv4 number used by the shared policy.
const nonPublicIpv4 = sql.join(
  PUBLIC_DESTINATION_ADDRESS_POLICY.ipv4NonPublicRanges.map(([start, end]) => {
    return sql`int8range(${start}, ${end}, '[]')`;
  }),
  sql`, `,
);

export const irohRelayNodes = pgTable(
  "iroh_relay_nodes",
  {
    ...irohRelayNodeColumns(),
    // Physical schema only until APIs ordering by priority drain and are excluded from rollback.
    legacyPriority: integer("priority").notNull().default(0),
  },
  (t) => {
    return [
      check("iroh_relay_nodes_scope", sql`${t.scope} ~ ${scopePattern}`),
      check(
        "iroh_relay_nodes_hostname",
        sql`CASE
          WHEN ${t.hostname} ~ '^[0-9.]+$' AND pg_input_is_valid(${t.hostname}, 'inet')
          THEN host(${t.hostname}::inet) = ${t.hostname}
            AND NOT ((${t.hostname}::inet - inet '0.0.0.0') <@ int8multirange(${nonPublicIpv4}))
          ELSE length(${t.hostname}) <= 253
            AND ${t.hostname} ~ '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?[.])+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$'
            AND ${t.hostname} !~ '(^|[.])(iroh[.](link|network)|n0[.](computer|network))$'
        END`.inlineParams(),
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
