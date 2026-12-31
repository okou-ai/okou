import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { and, eq, isNull, sql, type SQLWrapper } from "drizzle-orm";
import { nowDateSql } from "../../lib/time";

export interface RemoteDeviceOwner {
  readonly orgId: string;
  readonly userId: string;
}

export function remoteDeviceStatementTime() {
  return nowDateSql(sql`(statement_timestamp() AT TIME ZONE 'UTC')`);
}

export function remoteDeviceAllowed(connection: {
  readonly accessAllowed: SQLWrapper;
  readonly accessExpiresAt: SQLWrapper;
}) {
  return sql`${connection.accessAllowed} AND (${connection.accessExpiresAt} IS NULL OR ${connection.accessExpiresAt} > ${remoteDeviceStatementTime()})`;
}

export function connectionFields() {
  return {
    id: computerUseHosts.id,
    displayName: computerUseHosts.displayName,
    accessAllowed: computerUseHosts.accessAllowed,
    accessExpiresAt: computerUseHosts.accessExpiresAt,
  };
}

export function ownedConnection(owner: RemoteDeviceOwner, id?: string) {
  return and(
    eq(computerUseHosts.orgId, owner.orgId),
    eq(computerUseHosts.userId, owner.userId),
    id !== undefined ? eq(computerUseHosts.id, id) : undefined,
    isNull(computerUseHosts.revokedAt),
  );
}
