import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { orgMembersCache } from "@okouai/db/schema/org-members-cache";
import { workflowUserAutomationThreads } from "@okouai/db/schema/workflow";
import { and, eq, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { executionHasCreditsSql } from "./execution-credit-balance.service";

/** Reuse the run admission expiry boundaries for the current automation owner. */
export function workflowScheduleHasCredits(at: Date) {
  const db = new QueryBuilder();
  const owner = {
    orgId: workflowAutomations.orgId,
    userId: workflowAutomations.ownerUserId,
  };
  return executionHasCreditsSql(db, owner, at);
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
