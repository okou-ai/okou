import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { creditExpiresRecord } from "@okouai/db/schema/credit-expires-record";
import { orgMembersCache } from "@okouai/db/schema/org-members-cache";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { usagePackCreditGrants } from "@okouai/db/schema/usage-pack-credit-grant";
import { workflowUserAutomationThreads } from "@okouai/db/schema/workflow";
import { and, eq, exists, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { executionCreditQueries } from "./execution-credit-balance.service";

/** Reuse the run admission expiry boundaries for the current automation owner. */
export function workflowScheduleHasCredits(at: Date) {
  const db = new QueryBuilder();
  const owner = {
    orgId: workflowAutomations.orgId,
    userId: workflowAutomations.ownerUserId,
  };
  const { expired, pack } = executionCreditQueries(owner, at);
  const expiredTotal = db
    .select(expired.fields)
    .from(creditExpiresRecord)
    .where(expired.where);
  const memberPack = db
    .select({ id: usagePackCreditGrants.id })
    .from(usagePackCreditGrants)
    .where(pack.where);
  return exists(
    db
      .select({ id: orgMetadata.orgId })
      .from(orgMetadata)
      .where(
        and(
          eq(orgMetadata.orgId, owner.orgId),
          or(
            sql`CASE WHEN ${orgMetadata.credits} > 0
          THEN ${orgMetadata.credits} > COALESCE((${expiredTotal}), 0)
          ELSE false END`,
            exists(memberPack),
          ),
        ),
      ),
  );
}

export function dueLoopCreditCondition(at: Date) {
  // An unbound thread still needs its initial model resolved. A departed owner
  // still needs the poller's membership cleanup. Neither is a billing decision.
  const autoForCurrentMember = new QueryBuilder()
    .select({
      auto: eq(chatThreads.selectedModel, AUTO_SELECTED_MODEL),
    })
    .from(chatThreads)
    .innerJoin(
      orgMembersCache,
      and(
        eq(orgMembersCache.orgId, chatThreads.orgId),
        eq(orgMembersCache.userId, chatThreads.userId),
      ),
    )
    .where(
      and(
        eq(chatThreads.id, workflowUserAutomationThreads.chatThreadId),
        eq(chatThreads.orgId, workflowAutomations.orgId),
        eq(chatThreads.userId, workflowAutomations.ownerUserId),
      ),
    );
  return sql`CASE WHEN ${workflowAutomations.scheduleType} = 'loop'
    AND ${workflowAutomations.officialBlueprintKey} IS NULL
    AND (${autoForCurrentMember})
    THEN ${workflowScheduleHasCredits(at)} ELSE true END`;
}
