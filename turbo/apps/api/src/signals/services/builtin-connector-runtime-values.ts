import { connectors } from "@okouai/db/runtime/connector";
import { secrets } from "@okouai/db/schema/secret";
import { variables } from "@okouai/db/schema/variable";
import { and, eq, sql } from "drizzle-orm";
import { array, record, string } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";

/** Read the same account-local fields as Run bootstrap, never credential contents. */
export function builtinRuntimeValueColumns(owner: {
  readonly orgId: string;
  readonly userId: string;
}) {
  const id = sql`${connectors}.${sql.identifier(connectors.id.name)}`;
  const fieldScope = (table: typeof secrets | typeof variables) => {
    return and(
      eq(table.connectorId, id),
      eq(table.orgId, owner.orgId),
      eq(table.userId, owner.userId),
      eq(table.type, "connector"),
    );
  };
  return {
    secretNames: sql`to_jsonb(ARRAY(
      SELECT ${secrets.name} FROM ${secrets} WHERE ${fieldScope(secrets)}
    ))`.mapWith(zodDriverValueDecoder(array(string()))),
    variableValues: sql`COALESCE((
      SELECT jsonb_object_agg(${variables.name}, ${variables.value})
      FROM ${variables} WHERE ${fieldScope(variables)}
    ), '{}'::jsonb)`.mapWith(zodDriverValueDecoder(record(string(), string()))),
  };
}
