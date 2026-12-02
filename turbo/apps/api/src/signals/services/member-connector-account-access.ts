import { connectors } from "@okouai/db/runtime/connector";
import { and, eq, sql, type SQL } from "drizzle-orm";
import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { nowDateSql } from "../../lib/time";

interface MemberIdentity {
  readonly orgId: string | SQL;
  readonly userId: string | SQL;
}

export function memberConnectorAccountAllowed(
  account: {
    readonly chatAccessAllowed: boolean;
    readonly chatAccessExpiresAt: Date | null;
  },
  at: Date,
) {
  return (
    account.chatAccessAllowed &&
    (account.chatAccessExpiresAt === null || account.chatAccessExpiresAt > at)
  );
}

export function memberConnectorAccountAllowedSql() {
  const at = nowDateSql(sql`(statement_timestamp() AT TIME ZONE 'UTC')`);
  return sql`${connectors.chatAccessAllowed}
    AND (${connectors.chatAccessExpiresAt} IS NULL
      OR ${connectors.chatAccessExpiresAt} > ${at})`.mapWith(pgBooleanDecoder);
}

export function workflowEventConnectorAllowedSql(
  owner: MemberIdentity,
  connectionId: string,
) {
  return sql`EXISTS (SELECT 1 FROM ${connectors}
      WHERE ${and(
        eq(connectors.id, connectionId),
        eq(connectors.orgId, owner.orgId),
        eq(connectors.userId, owner.userId),
        memberConnectorAccountAllowedSql(),
      )})`;
}
