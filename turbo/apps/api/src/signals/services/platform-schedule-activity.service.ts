import type { TriggerSource } from "@okouai/api-contracts/contracts/logs";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { command } from "ccstate";
import { and, desc, eq, gte, inArray } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { db$ } from "../external/db";

/**
 * Platform schedules run at the platform's expense, so an occurrence is served
 * only when its owner started a Run in the same workspace within this window.
 */
const PLATFORM_SCHEDULE_ACTIVITY_WINDOW_MS = 7 * 24 * 60 * 60_000;

// A member starts these Runs from a chat surface. Automation, Agent, webhook
// and test Runs do not show that the member is still using Okou.
const MANUAL_RUN_TRIGGER_SOURCES = [
  "web",
  "slack",
  "discord",
  "wechat",
  "teams",
  "feishu",
  "lark",
  "email",
  "telegram",
  "agentphone",
  "github",
] as const satisfies readonly TriggerSource[];

function platformOwnerActivityCondition(
  owner: { readonly orgId: string; readonly userId: string },
  at: Date,
) {
  return and(
    eq(agentRuns.userId, owner.userId),
    eq(agentRuns.orgId, owner.orgId),
    inArray(agentRuns.triggerSource, [...MANUAL_RUN_TRIGGER_SOURCES]),
    gte(
      agentRuns.createdAt,
      new Date(at.getTime() - PLATFORM_SCHEDULE_ACTIVITY_WINDOW_MS),
    ),
  );
}

export function activePlatformScheduleOwnerQuery(
  owner: { readonly orgId: string; readonly userId: string },
  at: Date,
) {
  return new QueryBuilder()
    .select({ id: agentRuns.id })
    .from(agentRuns)
    .where(platformOwnerActivityCondition(owner, at))
    .limit(1);
}

/** The owner's latest manual Run in the window, or null when the owner is inactive. */
export const platformScheduleOwnerLastActiveAt$ = command(
  async (
    { get },
    owner: { readonly orgId: string; readonly userId: string },
    at: Date,
    signal: AbortSignal,
  ): Promise<Date | null> => {
    const [manualRun] = await get(db$)
      .select({ createdAt: agentRuns.createdAt })
      .from(agentRuns)
      .where(platformOwnerActivityCondition(owner, at))
      .orderBy(desc(agentRuns.createdAt))
      .limit(1);
    signal.throwIfAborted();
    return manualRun?.createdAt ?? null;
  },
);

export const platformScheduleOwnerIsActive$ = command(
  async (
    { set },
    owner: { readonly orgId: string; readonly userId: string },
    at: Date,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const lastActiveAt = await set(
      platformScheduleOwnerLastActiveAt$,
      owner,
      at,
      signal,
    );
    return lastActiveAt !== null;
  },
);
