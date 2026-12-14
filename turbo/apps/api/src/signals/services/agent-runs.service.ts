import { computed, type Computed } from "ccstate";
import { isOrgTier, type OrgTier } from "@okouai/api-contracts/contracts/orgs";
import type {
  ConcurrencyMemberUsage,
  QueueResponse,
} from "@okouai/api-contracts/contracts/runs";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { userCache } from "@okouai/db/schema/user-cache";
import { and, asc, count, desc, eq, inArray } from "drizzle-orm";

import { db$ } from "../external/db";
import {
  activePaidConcurrencySlots,
  cappedBaseConcurrencyLimit,
  totalConcurrencyLimit,
} from "./org-concurrency-entitlements.service";
import { orgPlanCapabilities } from "./org-plan-entitlement-read.service";

type RunningTaskItem = QueueResponse["runningTasks"][number];

interface RunningRunRow {
  readonly id: string;
  readonly runUserId: string;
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

/** One `active_agent_runs` row is one occupied slot; see the admission count. */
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
        .select({ userId: activeAgentRuns.userId, active })
        .from(activeAgentRuns)
        .where(eq(activeAgentRuns.orgId, orgId))
        .groupBy(activeAgentRuns.userId)
        .orderBy(desc(active), asc(activeAgentRuns.userId));
      const users =
        rows.length > 0
          ? await db
              .select({
                userId: userCache.userId,
                name: userCache.name,
                email: userCache.email,
              })
              .from(userCache)
              .where(
                inArray(
                  userCache.userId,
                  rows.map((row) => {
                    return row.userId;
                  }),
                ),
              )
          : [];
      const displayNames = new Map(
        users.map((user) => {
          return [user.userId, user.name?.trim() || user.email] as const;
        }),
      );

      return {
        memberUsage: rows.map((row) => {
          return {
            userId: row.userId,
            displayName: displayNames.get(row.userId) || "unknown",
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
        startedAt: activeAgentRuns.startedAt,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.orgId, orgId),
          eq(activeAgentRuns.status, "running"),
        ),
      )
      .orderBy(asc(activeAgentRuns.startedAt));
  });
}

function userEmailMap(
  runningRuns$: Computed<Promise<RunningRunRow[]>>,
): Computed<Promise<ReadonlyMap<string, string>>> {
  return computed(async (get): Promise<ReadonlyMap<string, string>> => {
    const runningRuns = await get(runningRuns$);
    const db = get(db$);
    const userIds = [
      ...new Set(
        runningRuns.map((run) => {
          return run.runUserId;
        }),
      ),
    ];
    const rows =
      userIds.length > 0
        ? await db
            .select({ userId: userCache.userId, email: userCache.email })
            .from(userCache)
            .where(inArray(userCache.userId, userIds))
        : [];
    return new Map(
      rows.map((row) => {
        return [row.userId, row.email] as const;
      }),
    );
  });
}

function runningTaskItem(
  run: RunningRunRow,
  userId: string,
  emails: ReadonlyMap<string, string>,
): RunningTaskItem {
  const isOwner = run.runUserId === userId;
  return {
    runId: isOwner ? run.id : null,
    userEmail: emails.get(run.runUserId) ?? "unknown",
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

// Include pending and finishing runs: each still occupies an admission slot.
// A detached run still counts, but never links to a thread outside this owner.
function activeComputers(orgId: string, userId: string) {
  return computed(async (get) => {
    const rows = await get(db$)
      .select({
        runId: activeAgentRuns.runId,
        threadId: chatThreads.id,
        title: chatThreads.title,
        createdAt: activeAgentRuns.createdAt,
      })
      .from(activeAgentRuns)
      .leftJoin(
        chatThreads,
        and(
          eq(chatThreads.id, activeAgentRuns.chatThreadId),
          eq(chatThreads.orgId, orgId),
          eq(chatThreads.userId, userId),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.orgId, orgId),
          eq(activeAgentRuns.userId, userId),
        ),
      )
      .orderBy(asc(activeAgentRuns.createdAt));
    return rows.map(({ createdAt, ...row }) => {
      return { ...row, activeSince: createdAt.toISOString() };
    });
  });
}

export function agentRunQueueStatus(args: {
  readonly userId: string;
  readonly orgId: string;
  readonly orgTier: OrgTier;
  readonly computers: boolean;
}): Computed<Promise<QueueResponse>> {
  const computers$ = args.computers
    ? activeComputers(args.orgId, args.userId)
    : null;
  const usage$ = concurrencyUsage(args.orgId);
  const runningRuns$ = runningRunRows(args.orgId);
  const paidSlots$ = activePaidConcurrencySlots(args.orgId);
  const capabilities$ = orgPlanCapabilities(args.orgId);
  const emails$ = userEmailMap(runningRuns$);
  return computed(async (get): Promise<QueueResponse> => {
    const [usage, runningRuns, paidSlots, capabilities, myComputers] =
      await Promise.all([
        get(usage$),
        get(runningRuns$),
        get(paidSlots$),
        get(capabilities$),
        computers$ ? get(computers$) : undefined,
      ]);
    const { memberUsage } = usage;
    const limit = effectiveConcurrencyLimit(
      capabilities?.baseConcurrencyLimit ?? 0,
      paidSlots,
    );
    const active = memberUsage.reduce((total, member) => {
      return total + member.active;
    }, 0);
    const emails = await get(emails$);

    return {
      concurrency: {
        tier: args.orgTier,
        limit,
        active,
        available: limit === 0 ? -1 : Math.max(0, limit - active),
        memberUsage,
      },
      ...(myComputers ? { myComputers } : {}),
      runningTasks: runningRuns.map((run) => {
        return runningTaskItem(run, args.userId, emails);
      }),
    };
  });
}
