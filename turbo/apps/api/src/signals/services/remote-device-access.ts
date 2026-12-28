import { sql, type SQLWrapper } from "drizzle-orm";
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
