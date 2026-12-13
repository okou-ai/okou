import { and, eq, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { enum as zEnum } from "zod";
import {
  pgBooleanDecoder,
  pgTextDecoder,
  pgIntegerDecoder,
  zodEnumDriverValueDecoder,
} from "../../lib/db-structured-result";
import {
  networkConfigTable,
  type NetworkOwner,
  type NetworkProvider,
} from "./network-config-model";

const protocolDecoder = zodEnumDriverValueDecoder(zEnum(["ssh", "vnc"]));

// The network metadata contract still includes a host reference collection.
// Preserve its typed, empty projection until installed consumers drain.
export function networkReferencesQuery() {
  return new QueryBuilder()
    .select({
      protocol: sql`NULL::text`.mapWith(protocolDecoder).as("ref_protocol"),
      id: sql`NULL::uuid`.mapWith(pgTextDecoder).as("ref_id"),
      userId: sql`NULL::text`.mapWith(pgTextDecoder).as("ref_user_id"),
      displayName: sql`NULL::text`
        .mapWith(pgTextDecoder)
        .as("ref_display_name"),
      generation: sql`NULL::integer`
        .mapWith(pgIntegerDecoder)
        .as("ref_generation"),
      rfb: sql`false`.mapWith(pgBooleanDecoder).as("ref_rfb"),
      kdc: sql`false`.mapWith(pgBooleanDecoder).as("ref_kdc"),
    })
    .from(sql`(SELECT 1) AS empty_refs`)
    .where(sql`false`);
}

export function networkConfigListReads(
  provider: NetworkProvider,
  owner: NetworkOwner,
) {
  const table = networkConfigTable(provider);
  const refs = networkReferencesQuery().as("network_host_references");
  const predicate = and(
    eq(table.orgId, owner.orgId),
    or(
      eq(table.scope, "organization"),
      and(eq(table.scope, "personal"), eq(table.userId, owner.userId)),
    ),
  );
  return { table, refs, predicate };
}
