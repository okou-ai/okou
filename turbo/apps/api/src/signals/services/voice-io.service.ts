import { command, computed, type Computed } from "ccstate";
import type { AudioInputQuotaResponse } from "@okouai/api-contracts/contracts/voice-io-quota";
import { userBehaviorCount } from "@okouai/db/schema/user-behavior-count";
import { and, eq, inArray, sql } from "drizzle-orm";

import { db$, writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";
import {
  AUDIO_INPUT_BEHAVIOR_KEY,
  sttDailyDurationKey,
  sttDailyRateKey,
} from "./voice-io-limits";
import { orgPlanCapabilities } from "./org-plan-entitlement-read.service";

interface AudioInputQuotaIdentity {
  readonly orgId: string;
  readonly userId: string;
}

function userBehaviorCountsWhere(
  orgId: string,
  userId: string,
  behaviorKeys: readonly string[],
) {
  return and(
    eq(userBehaviorCount.orgId, orgId),
    eq(userBehaviorCount.userId, userId),
    inArray(userBehaviorCount.behaviorKey, [...behaviorKeys]),
  );
}

function toUserBehaviorCountMap(
  rows: readonly { readonly key: string; readonly count: number }[],
): Map<string, number> {
  return new Map(
    rows.map((row): readonly [string, number] => {
      return [row.key, row.count];
    }),
  );
}

export const loadUserBehaviorCounts$ = command(
  async (
    { get },
    orgId: string,
    userId: string,
    behaviorKeys: readonly string[],
  ): Promise<Map<string, number>> => {
    const rows = await get(db$)
      .select({
        key: userBehaviorCount.behaviorKey,
        count: userBehaviorCount.count,
      })
      .from(userBehaviorCount)
      .where(userBehaviorCountsWhere(orgId, userId, behaviorKeys));
    return toUserBehaviorCountMap(rows);
  },
);

export const incrementUserBehaviorCounts$ = command(
  async (
    { set },
    orgId: string,
    userId: string,
    increments: readonly {
      readonly behaviorKey: string;
      readonly count: number;
    }[],
    signal: AbortSignal,
  ): Promise<void> => {
    await set(writeDb$)
      .insert(userBehaviorCount)
      .values(
        increments.map((entry) => {
          return {
            orgId,
            userId,
            behaviorKey: entry.behaviorKey,
            count: entry.count,
          };
        }),
      )
      .onConflictDoUpdate({
        target: [
          userBehaviorCount.orgId,
          userBehaviorCount.userId,
          userBehaviorCount.behaviorKey,
        ],
        set: {
          count: sql`${userBehaviorCount.count} + EXCLUDED.count`,
          lastAt: sql`now()`,
        },
      });
    signal.throwIfAborted();
  },
);

export const recordAudioInputUsage$ = command(
  async ({ set }, orgId: string, userId: string, signal: AbortSignal) => {
    await set(
      incrementUserBehaviorCounts$,
      orgId,
      userId,
      [{ behaviorKey: AUDIO_INPUT_BEHAVIOR_KEY, count: 1 }],
      signal,
    );
  },
);

function blockedQuota(count: number, limit: number): AudioInputQuotaResponse {
  return { allowed: false, count, limit };
}

function lifetimeQuota(
  limit: number | null,
  count: number,
): AudioInputQuotaResponse {
  if (limit === null) {
    return { allowed: true, count: 0, limit: null };
  }

  return {
    allowed: count < limit,
    count,
    limit,
  };
}

export function audioInputLifetimeQuota(
  identity$: Computed<AudioInputQuotaIdentity>,
): Computed<Promise<AudioInputQuotaResponse>> {
  const orgId$ = computed((get) => {
    return get(identity$).orgId;
  });
  const capabilities$ = orgPlanCapabilities(orgId$);
  return computed(async (get): Promise<AudioInputQuotaResponse> => {
    const { orgId, userId } = get(identity$);
    const db = get(db$);
    const capabilities = await get(capabilities$);
    const lifetimeLimit = capabilities ? capabilities.audioLifetimeLimit : 0;

    if (lifetimeLimit === null) {
      return lifetimeQuota(lifetimeLimit, 0);
    }

    const rows = await db
      .select({
        key: userBehaviorCount.behaviorKey,
        count: userBehaviorCount.count,
      })
      .from(userBehaviorCount)
      .where(
        userBehaviorCountsWhere(orgId, userId, [AUDIO_INPUT_BEHAVIOR_KEY]),
      );
    const counts = toUserBehaviorCountMap(rows);

    return lifetimeQuota(
      lifetimeLimit,
      counts.get(AUDIO_INPUT_BEHAVIOR_KEY) ?? 0,
    );
  });
}

export function audioInputQuota(
  identity$: Computed<AudioInputQuotaIdentity>,
): Computed<Promise<AudioInputQuotaResponse>> {
  const orgId$ = computed((get) => {
    return get(identity$).orgId;
  });
  const capabilities$ = orgPlanCapabilities(orgId$);
  return computed(async (get): Promise<AudioInputQuotaResponse> => {
    const { orgId, userId } = get(identity$);
    const db = get(db$);
    const today = nowDate();
    const rateKey = sttDailyRateKey(today);
    const durationKey = sttDailyDurationKey(today);

    const capabilities = await get(capabilities$);
    const lifetimeLimit = capabilities ? capabilities.audioLifetimeLimit : 0;
    const rateLimit = capabilities?.audioDailyRateLimit ?? 0;
    const durationLimit = capabilities?.audioDailyDurationSeconds ?? 0;

    const rows = await db
      .select({
        key: userBehaviorCount.behaviorKey,
        count: userBehaviorCount.count,
      })
      .from(userBehaviorCount)
      .where(
        userBehaviorCountsWhere(orgId, userId, [
          AUDIO_INPUT_BEHAVIOR_KEY,
          rateKey,
          durationKey,
        ]),
      );
    const counts = toUserBehaviorCountMap(rows);

    const rateCount = counts.get(rateKey) ?? 0;
    if (rateCount >= rateLimit) {
      return blockedQuota(rateCount, rateLimit);
    }

    const durationCount = counts.get(durationKey) ?? 0;
    if (durationCount >= durationLimit) {
      return blockedQuota(durationCount, durationLimit);
    }

    const count = counts.get(AUDIO_INPUT_BEHAVIOR_KEY) ?? 0;
    return lifetimeQuota(lifetimeLimit, count);
  });
}
