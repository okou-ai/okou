import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import {
  connectorEvents,
  connectorPermissionEvents,
} from "@okouai/db/schema/connector-event";
import { sql } from "drizzle-orm";

// Use in RETURNING, including data-changing CTEs. The database ignores custom
// rows before reserving a sequence, even for writes shared by both kinds.
export function connectorMutation(removed = false) {
  return sql`public.connector_mutation(${connectors}, ${removed})`.mapWith(
    connectorEvents.seqId,
  );
}

export function connectorPermissionMutation(removed = false) {
  return sql`public.connector_permission_mutation(${connectorPermissionGrants}, ${removed})`.mapWith(
    connectorPermissionEvents.seqId,
  );
}
