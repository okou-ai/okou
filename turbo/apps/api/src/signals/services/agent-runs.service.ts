import { computed, type Computed } from "ccstate";
import { isOrgTier, type OrgTier } from "@okouai/api-contracts/contracts/orgs";
import type {
  ConcurrencyMemberUsage,
  QueueResponse,
} from "@okouai/api-contracts/contracts/runs";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { userCache } from "@okouai/db/schema/user-cache";
import { and, asc, count, desc, eq } from "drizzle-orm";

import { db$ } from "../external/db";
import {
  activePaidConcurrencySlots,
  occupiesOrgSlot,
  cappedBaseConcurrencyLimit,
  totalConcurrencyLimit,
} from "./org-concurrency-entitlements.service";
import { orgPlanCapabilities } from "./org-plan-entitlement-read.service";

type RunningTaskItem = QueueResponse["runningTasks"][number];

interface RunningRunRow {
  readonly id: string;
  readonly runUserId: string;
  readonly userEmail: string | null;
  readonly startedAt: Date | null;
}

function effectiveConcurrencyLimit(
  baseLimit: number,
  paidSlots: number,
): number {
  const cappedBaseLimit = cappedBaseConcurrencyLimit(baseLimit);
  const displayedBaseLimit = Number.isFinite(cappedBaseLimit)
    ? cappedBaseLimit
    : baseLimit;
  return totalConcurrencyLimit({
    baseLimit: displayedBaseLimit,
    paidSlots,
  });
}

function concurrencyUsage(orgId: string): Computed<
  Promise<{
    readonly memberUsage: ConcurrencyMemberUsage[];
  }>
> {
  return computed(
    async (
      get,
    ): Promise<{
      readonly memberUsage: ConcurrencyMemberUsage[];
    }> => {
      const db = get(db$);
      const active = count();
      const rows = await db
        .select({
          userId: activeAgentRuns.userId,
          name: userCache.name,
          email: userCache.email,
          active,
        })
        .from(activeAgentRuns)
        .leftJoin(userCache, eq(userCache.userId, activeAgentRuns.userId))
        .where(occupiesOrgSlot(orgId))
        .groupBy(activeAgentRuns.userId, userCache.name, userCache.email)
        .orderBy(desc(active), asc(activeAgentRuns.userId));

      return {
        memberUsage: rows.map((row) => {
          return {
            userId: row.userId,
            displayName: row.name?.trim() || row.email || "unknown",
            active: row.active,
          };
        }),
      };
    },
  );
}

function runningRunRows(orgId: string): Computed<Promise<RunningRunRow[]>> {
  return computed(async (get): Promise<RunningRunRow[]> => {
    const db = get(db$);
    return await db
      .select({
        id: activeAgentRuns.runId,
        runUserId: activeAgentRuns.userId,
        userEmail: userCache.email,
        startedAt: activeAgentRuns.startedAt,
      })
      .from(activeAgentRuns)
      .leftJoin(userCache, eq(userCache.userId, activeAgentRuns.userId))
      .where(and(occupiesOrgSlot(orgId), eq(activeAgentRuns.status, "running")))
      .orderBy(asc(activeAgentRuns.startedAt));
  });
}

function runningTaskItem(run: RunningRunRow, userId: string): RunningTaskItem {
  const isOwner = run.runUserId === userId;
  return {
    runId: isOwner ? run.id : null,
    userEmail: run.userEmail ?? "unknown",
    startedAt: run.startedAt?.toISOString() ?? null,
    isOwner,
  };
}

export function organizationTier(orgId: string): Computed<Promise<OrgTier>> {
  return computed(async (get): Promise<OrgTier> => {
    const [row] = await get(db$)
      .select({ tier: orgMetadata.tier })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, orgId))
      .limit(1);

    if (isOrgTier(row?.tier)) {
      return row.tier;
    }
    return "limited-free-1";
  });
}

export function agentRunQueueStatus(args: {
  readonly userId: string;
  readonly orgId: string;
  readonly orgTier: OrgTier;
}): Computed<Promise<QueueResponse>> {
  const usage$ = concurrencyUsage(args.orgId);
  const runningRuns$ = runningRunRows(args.orgId);
  const paidSlots$ = activePaidConcurrencySlots(args.orgId);
  const capabilities$ = orgPlanCapabilities(args.orgId);
  return computed(async (get): Promise<QueueResponse> => {
    const [usage, runningRuns, paidSlots, capabilities] = await Promise.all([
      get(usage$),
      get(runningRuns$),
      get(paidSlots$),
      get(capabilities$),
    ]);
    const { memberUsage } = usage;
    const limit = effectiveConcurrencyLimit(
      capabilities?.baseConcurrencyLimit ?? 0,
      paidSlots,
    );
    const active = memberUsage.reduce((total, member) => {
      return total + member.active;
    }, 0);

    return {
      concurrency: {
        tier: args.orgTier,
        limit,
        active,
        available: limit === 0 ? -1 : Math.max(0, limit - active),
        memberUsage,
      },
      runningTasks: runningRuns.map((run) => {
        return runningTaskItem(run, args.userId);
      }),
    };
  });
}
