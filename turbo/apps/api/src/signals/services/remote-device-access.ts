import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, exists, sql, type SQLWrapper } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { nowDateSql } from "../../lib/time";

export interface RemoteDeviceOwner {
  readonly orgId: string;
  readonly userId: string;
}

interface SqlOwner {
  readonly orgId: string | SQLWrapper;
  readonly userId: string | SQLWrapper;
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

export function remoteDeviceRunActive(
  owner: SqlOwner,
  runId: string | SQLWrapper,
  threadId?: string,
) {
  return exists(
    new QueryBuilder()
      .select({ id: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, activeAgentRuns.chatThreadId),
          eq(chatThreads.orgId, activeAgentRuns.orgId),
          eq(chatThreads.userId, activeAgentRuns.userId),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, runId),
          eq(activeAgentRuns.orgId, owner.orgId),
          eq(activeAgentRuns.userId, owner.userId),
          eq(activeAgentRuns.status, "running"),
          threadId ? eq(chatThreads.id, threadId) : undefined,
        ),
      ),
  );
}
