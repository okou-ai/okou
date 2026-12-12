import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageSchema,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { number, object, string } from "zod";

import type { StoredSubscriptionUsageCache } from "./model-provider-account.service";

const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;

const storedSubscriptionUsageCacheSchema = object({
  accountEmail: string().nullable().optional(),
  workspaceName: string().nullable().optional(),
  planType: string().nullable().optional(),
  subscriptionResetPeriod: string().nullable().optional(),
  subscriptionNextResetAt: string().nullable().optional(),
  subscriptionUsage: modelProviderSubscriptionUsageSchema.nullable().optional(),
  subscriptionCredits: modelProviderSubscriptionCreditsSchema
    .nullable()
    .optional(),
  subscriptionResetCredits: number().int().nonnegative().nullable().optional(),
  subscriptionResetCreditsNextExpiresAt: string().nullable().optional(),
});

type UsageWindow = NonNullable<
  ModelProviderResponse["subscriptionUsage"]
>["fiveHour"];

function usableWindow(window: UsageWindow | undefined, nowMs: number) {
  return window &&
    (window.remainingPercent !== null || window.usedPercent !== null) &&
    (!window.resetAt || Date.parse(window.resetAt) > nowMs)
    ? window
    : null;
}

function fresh(
  cached: StoredSubscriptionUsageCache | undefined,
  nowMs: number,
) {
  return Boolean(
    cached?.cachedAt &&
    nowMs - cached.cachedAt.getTime() < SUBSCRIPTION_USAGE_CACHE_TTL_MS,
  );
}

function creditExpiry(
  snapshot: ModelProviderSubscriptionUsageCache,
  nowMs: number,
) {
  const expiry = snapshot.subscriptionResetCreditsNextExpiresAt;
  return snapshot.subscriptionResetCredits !== 0 &&
    expiry &&
    Date.parse(expiry) > nowMs
    ? expiry
    : null;
}

export function applyCachedSubscriptionUsage(
  provider: ModelProviderResponse,
  cached: StoredSubscriptionUsageCache,
  nowMs: number,
): ModelProviderResponse | null {
  if (!fresh(cached, nowMs)) {
    return null;
  }
  const data = storedSubscriptionUsageCacheSchema.safeParse(
    cached.snapshot,
  ).data;
  const usage = data?.subscriptionUsage;
  if (
    !cached.cachedAt ||
    !usage ||
    (!usage.fiveHour && !usage.weekly) ||
    (usage.fiveHour && !usableWindow(usage.fiveHour, nowMs)) ||
    (usage.weekly && !usableWindow(usage.weekly, nowMs))
  ) {
    return null;
  }
  const cachedNextResetAt = data.subscriptionNextResetAt ?? null;
  return {
    ...provider,
    accountEmail: data.accountEmail ?? provider.accountEmail,
    workspaceName: data.workspaceName ?? provider.workspaceName,
    planType: provider.planType ?? data.planType,
    subscriptionResetPeriod: cachedNextResetAt
      ? (data.subscriptionResetPeriod ?? null)
      : provider.subscriptionResetPeriod,
    subscriptionNextResetAt:
      cachedNextResetAt ?? provider.subscriptionNextResetAt,
    subscriptionUsage: usage,
    subscriptionUsageCachedAt: cached.cachedAt.toISOString(),
    ...(data.subscriptionCredits !== undefined
      ? { subscriptionCredits: data.subscriptionCredits }
      : {}),
    subscriptionResetCredits:
      data.subscriptionResetCredits ?? provider.subscriptionResetCredits,
    subscriptionResetCreditsNextExpiresAt: creditExpiry(data, nowMs),
  };
}

// An outage cannot tell us that capacity returned. A known exhaustion lasts
// until its own reset, or only until the cache expires if no reset was supplied.
function stillExhausted(
  window: UsageWindow | undefined,
  withinTtl: boolean,
  nowMs: number,
) {
  return window?.remainingPercent === 0 && (window.resetAt || withinTtl)
    ? usableWindow(window, nowMs)
    : null;
}

function mergeUsage(
  observed: ModelProviderResponse["subscriptionUsage"],
  prior: ModelProviderResponse["subscriptionUsage"],
  withinTtl: boolean,
  nowMs: number,
) {
  const fiveHour = usableWindow(observed?.fiveHour, nowMs);
  const weekly = usableWindow(observed?.weekly, nowMs);
  const usage = {
    fiveHour: fiveHour ?? stillExhausted(prior?.fiveHour, withinTtl, nowMs),
    weekly: weekly ?? stillExhausted(prior?.weekly, withinTtl, nowMs),
  };

  return {
    hasUsage: Boolean(fiveHour || weekly),
    reused: usage.fiveHour !== fiveHour || usage.weekly !== weekly,
    subscriptionUsage: usage.fiveHour || usage.weekly ? usage : null,
  };
}

function mergeCredits(
  observed: ModelProviderSubscriptionUsageCache | null | undefined,
  prior: ModelProviderSubscriptionUsageCache | undefined,
  nowMs: number,
) {
  const subscriptionCredits =
    observed?.subscriptionCredits ?? prior?.subscriptionCredits;
  const subscriptionResetCredits =
    observed?.subscriptionResetCredits ?? prior?.subscriptionResetCredits;
  const subscriptionResetCreditsNextExpiresAt = creditExpiry(
    {
      subscriptionResetCredits,
      subscriptionResetCreditsNextExpiresAt:
        observed?.subscriptionResetCreditsNextExpiresAt ??
        prior?.subscriptionResetCreditsNextExpiresAt,
    },
    nowMs,
  );
  return {
    fields: {
      ...(subscriptionCredits !== undefined ? { subscriptionCredits } : {}),
      ...(subscriptionResetCredits !== undefined
        ? { subscriptionResetCredits }
        : {}),
      subscriptionResetCreditsNextExpiresAt,
    },
    reused: Boolean(
      (subscriptionCredits && !observed?.subscriptionCredits) ||
      (typeof subscriptionResetCredits === "number" &&
        typeof observed?.subscriptionResetCredits !== "number") ||
      (subscriptionResetCreditsNextExpiresAt &&
        !observed?.subscriptionResetCreditsNextExpiresAt),
    ),
  };
}

interface SubscriptionRead {
  readonly provider: ModelProviderResponse;
  readonly previous?: StoredSubscriptionUsageCache;
  readonly observed?: ModelProviderSubscriptionUsageCache | null;
  readonly nowMs: number;
  readonly observedAt?: Date;
  readonly retryAfterMs?: number;
}

export function subscriptionReadResult(args: SubscriptionRead) {
  const { provider, previous, observed, nowMs } = args;
  const prior =
    previous &&
    storedSubscriptionUsageCacheSchema.safeParse(previous.snapshot).data;
  const withinTtl = fresh(previous, nowMs);
  const credits = mergeCredits(observed, withinTtl ? prior : undefined, nowMs);
  const { subscriptionUsage, hasUsage, reused } = mergeUsage(
    observed?.subscriptionUsage,
    prior?.subscriptionUsage,
    withinTtl,
    nowMs,
  );
  // One timestamp covers the snapshot. Carrying forward an older observation
  // must never give it another five minutes.
  const cachedAt =
    hasUsage && !reused && !credits.reused
      ? args.observedAt
      : previous?.cachedAt;
  const response: ModelProviderResponse = {
    ...provider,
    ...credits.fields,
    subscriptionUsage,
    subscriptionUsageCachedAt:
      subscriptionUsage && cachedAt ? cachedAt.toISOString() : null,
  };

  const snapshot = hasUsage
    ? { ...observed, ...credits.fields, subscriptionUsage }
    : retainUsageSnapshot(args, credits.fields);
  return { response, cachedAt, snapshot };
}

// A partial response can establish a new tier or a zero credit count
// without replacing the last good quota or moving its timestamp.
function retainUsageSnapshot(
  { previous, observed, retryAfterMs }: SubscriptionRead,
  credits: ReturnType<typeof mergeCredits>["fields"],
): ModelProviderSubscriptionUsageCache | null {
  if (!previous && !retryAfterMs && !observed) {
    return null;
  }
  return {
    ...previous?.snapshot,
    pendingRead: undefined,
    antigravityQuotaRetryAfterMs:
      retryAfterMs ?? previous?.snapshot.antigravityQuotaRetryAfterMs,
    ...(observed?.planType ? { planType: observed.planType } : {}),
    ...(observed ? credits : {}),
  };
}
