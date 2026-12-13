import { and, eq, exists, isNull, ne, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { REMOTE_SHARE_CAPABILITY } from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import { remoteShares as shares } from "@okouai/db/schema/remote-sharing";
import type { RemoteDeviceOwner } from "./remote-device-access";
import { NODE_HOST_SESSION_PREFIX } from "./computer-use-host-auth.service";
export function shareableHost() {
  return and(
    sql`${hosts.sessionId} LIKE ${NODE_HOST_SESSION_PREFIX + "%"}`,
    sql`${hosts.supportedCapabilities} @> jsonb_build_array(${REMOTE_SHARE_CAPABILITY}::text)`,
    isNull(hosts.revokedAt),
  );
}

export function recipientAccess(actor: RemoteDeviceOwner) {
  return and(
    eq(hosts.orgId, actor.orgId),
    ne(hosts.userId, actor.userId),
    shareableHost(),
    eq(shares.connectionId, hosts.id),
    or(
      eq(shares.organization, true),
      sql`${actor.userId} = ANY(${shares.members})`,
    ),
  );
}
export function sharedConnection(actor: RemoteDeviceOwner) {
  return exists(
    new QueryBuilder()
      .select({ id: shares.connectionId })
      .from(shares)
      .where(recipientAccess(actor)),
  );
}
