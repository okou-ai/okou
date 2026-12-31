import { computed } from "ccstate";
import { and, eq, exists, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { activeAgentRuns as runs } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { organizationAuthContext$ } from "./auth-context";
import { db$ } from "../external/db";
import { remoteDeviceStatementTime } from "../services/remote-device-access";

function activeRun(auth: { runId: string; orgId: string; userId: string }) {
  return and(
    eq(runs.runId, auth.runId),
    eq(runs.orgId, auth.orgId),
    eq(runs.userId, auth.userId),
    eq(runs.status, "running"),
    eq(chatThreads.orgId, auth.orgId),
    eq(chatThreads.userId, auth.userId),
  );
}

export function remoteCredentialActive(expiresAt: number) {
  return sql`${remoteDeviceStatementTime()} < (to_timestamp(${expiresAt}) AT TIME ZONE 'UTC')`;
}

// Recheck the Run at statement time so a Run that ends after admission
// cannot authorize a write or the final grant read.
export const activeAgentRun$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    return undefined;
  }
  return exists(
    new QueryBuilder()
      .select({ id: runs.runId })
      .from(runs)
      .innerJoin(chatThreads, eq(chatThreads.id, runs.chatThreadId))
      .where(activeRun(auth)),
  );
});

export const sandboxActivity$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    return null;
  }
  const [row] = await get(db$)
    .select({ threadId: chatThreads.id, title: chatThreads.title })
    .from(runs)
    .innerJoin(chatThreads, eq(chatThreads.id, runs.chatThreadId))
    .where(activeRun(auth))
    .limit(1);
  return row
    ? { threadId: row.threadId, threadTitle: row.title?.trim() || null }
    : null;
});
