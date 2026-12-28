import { computed } from "ccstate";
import { and, eq, exists, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { activeAgentRuns as runs } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { organizationAuthContext$ } from "./auth-context";
import type { AgentIdentity } from "../../types/auth";
import { db$ } from "../external/db";
import { remoteDeviceStatementTime } from "../services/remote-device-access";

// Keep the caller of a device operation independent of the credential source.
export const remoteIdentity$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent" && auth.tokenType !== "remote-agent") {
    return {
      tokenType: auth.tokenType,
      orgId: auth.orgId,
      userId: auth.userId,
    };
  }
  const identity: AgentIdentity = {
    tokenType: "agent",
    orgId: auth.orgId,
    userId: auth.userId,
    capabilities: auth.capabilities,
  };
  return identity;
});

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

// Pass a statement-time predicate so a credential revoked between admission
// and a write (or the final grant read) cannot authorize that operation.
export const agentCredential$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType === "remote-agent") {
    return {
      active: remoteCredentialActive(auth.expiresAt),
      browserSessionId: auth.browserSessionId,
      expiresAt: auth.expiresAt,
    };
  }
  if (auth.tokenType !== "agent") {
    return undefined;
  }
  return {
    active: exists(
      new QueryBuilder()
        .select({ id: runs.runId })
        .from(runs)
        .innerJoin(chatThreads, eq(chatThreads.id, runs.chatThreadId))
        .where(activeRun(auth)),
    ),
    // Existing sandbox Chrome tickets must renew with the same UUID. Require
    // browserSessionId after old issuers and rollback targets retire and
    // the last two-hour credentials and their owners finish draining (#60703).
    browserSessionId: auth.browserSessionId ?? auth.runId,
    expiresAt: undefined,
  };
});

// Only sandbox clients need the legacy Chat action URL and Desktop activity label.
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
