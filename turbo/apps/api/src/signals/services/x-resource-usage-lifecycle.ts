import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";

/** Sample the database clock, not a transaction's potentially stale timestamp. */
export function xResourceClockQuery() {
  const expression = sql`clock_timestamp() AT TIME ZONE 'UTC'`;
  return new QueryBuilder()
    .select({
      // Borrow a `timestamp without time zone` column only for its Date decoder.
      at: expression.mapWith(activeAgentRuns.createdAt).as("at"),
    })
    .from(sql`(VALUES (1)) AS x_resource_clock`)
    .as("x_resource_clock_sample");
}
