import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageSchema,
  modelProviderSubscriptionUsageWindowSchema,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { number, object, string, enum as zEnum } from "zod";

import type { StoredSubscriptionUsageCache } from "./model-provider-account.service";

const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;

const storedSubscriptionUsageCacheSchema = object({
  retainedExhaustion: object({
    period: zEnum(["fiveHour", "weekly"]),
    value: modelProviderSubscriptionUsageWindowSchema,
    cachedAtMs: number(),
  }).optional(),
  separateBalance: object({
    value: modelProviderSubscriptionCreditsSchema,
    cachedAtMs: number(),
  }).optional(),
  separateResetCount: object({
    value: number().int().nonnegative(),
    cachedAtMs: number(),
  }).optional(),
  resetCreditExpiryTrustedUntilMs: number().optional(),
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

function fresh(cachedAtMs: number | undefined, nowMs: number) {
  return (
    cachedAtMs !== undefined &&
    nowMs - cachedAtMs < SUBSCRIPTION_USAGE_CACHE_TTL_MS
  );
}

// Clients can reconstruct a window from this pair when quota is unavailable.
export function subscriptionResetFields(
  source: ModelProviderSubscriptionUsageCache,
  nowMs: number,
) {
  const next = source.subscriptionNextResetAt;
  return next && Date.parse(next) > nowMs
    ? {
        subscriptionResetPeriod: source.subscriptionResetPeriod ?? null,
        subscriptionNextResetAt: next,
      }
    : { subscriptionResetPeriod: null, subscriptionNextResetAt: null };
}

export interface SubscriptionResult {
  readonly provider: ModelProviderResponse;
  readonly snapshot?: ModelProviderSubscriptionUsageCache;
  readonly cachedAt?: Date | null;
  readonly hasUsage: boolean;
}

// A completed read can still supply one window after another has reset.
// subscriptionResponse checks each reading at the time the list returns.
export function storedSubscriptionUsage(
  provider: ModelProviderResponse,
  cached: StoredSubscriptionUsageCache,
  nowMs: number,
) {
  if (!cached.cachedAt || !fresh(cached.cachedAt.getTime(), nowMs)) {
    return null;
  }
  const data = storedSubscriptionUsageCacheSchema.safeParse(
    cached.snapshot,
  ).data;
  const usage = data?.subscriptionUsage;
  if (!usage || (!usage.fiveHour && !usage.weekly)) {
    return null;
  }
  return {
    provider: {
      ...provider,
      accountEmail: data.accountEmail ?? provider.accountEmail,
      workspaceName: data.workspaceName ?? provider.workspaceName,
      planType: provider.planType ?? data.planType,
    },
    snapshot: data,
    cachedAt: cached.cachedAt,
    hasUsage: true,
  };
}

// Before starting a read, any elapsed window makes the account due again.
export function subscriptionWindowsCurrent(
  snapshot: ModelProviderSubscriptionUsageCache,
  nowMs: number,
) {
  const usage = snapshot.subscriptionUsage;
  const retained = snapshot.retainedExhaustion;
  return (
    (!usage?.fiveHour || usableWindow(usage.fiveHour, nowMs) !== null) &&
    (!usage?.weekly || usableWindow(usage.weekly, nowMs) !== null) &&
    (!retained || activeExhaustion(retained, nowMs))
  );
}

type QuotaReading = NonNullable<
  ModelProviderSubscriptionUsageCache["retainedExhaustion"]
>;

// A known exhaustion lasts until its reset, or for five minutes from
// the original reading if the provider gave no reset time.
function activeExhaustion(reading: QuotaReading, nowMs: number) {
  const { value, cachedAtMs } = reading;
  return (
    value.remainingPercent === 0 &&
    (value.resetAt
      ? Date.parse(value.resetAt) > nowMs
      : fresh(cachedAtMs, nowMs))
  );
}

function quotaReading(
  snapshot: ModelProviderSubscriptionUsageCache | undefined,
  period: QuotaReading["period"],
  cachedAtMs: number | undefined,
  nowMs: number,
  hasUsage: boolean,
) {
  const retained = snapshot?.retainedExhaustion;
  if (retained?.period === period) {
    return activeExhaustion(retained, nowMs) ? retained : undefined;
  }
  const value = snapshot?.subscriptionUsage?.[period];
  if (!value || cachedAtMs === undefined) {
    return undefined;
  }
  const reading = { period, value, cachedAtMs };
  return (hasUsage && fresh(cachedAtMs, nowMs) && usableWindow(value, nowMs)) ||
    activeExhaustion(reading, nowMs)
    ? reading
    : undefined;
}

interface ObservedSubscription {
  readonly snapshot: ModelProviderSubscriptionUsageCache;
  readonly startedAtMs: number;
  // A forced refresh can advance this timestamp beyond the actual start.
  readonly cachedAt: Date;
}

function mergeUsage(
  observation: ObservedSubscription,
  prior: ModelProviderSubscriptionUsageCache | undefined,
  previousMs: number | undefined,
) {
  // Keep windows valid when the read started. If one resets during the read,
  // the response omits it and the next request still sees that it is due.
  const { snapshot, startedAtMs } = observation;
  const usage = snapshot.subscriptionUsage;
  const fiveHour = usableWindow(usage?.fiveHour, startedAtMs);
  const weekly = usableWindow(usage?.weekly, startedAtMs);
  if (!fiveHour && !weekly) {
    return null;
  }
  const missing = !fiveHour ? "fiveHour" : !weekly ? "weekly" : undefined;
  return {
    subscriptionUsage: { fiveHour, weekly },
    retainedExhaustion:
      missing && quotaReading(prior, missing, previousMs, startedAtMs, false),
  };
}

function creditReading<T>(
  value: T | null | undefined,
  cachedAtMs: number | undefined,
  separate: { readonly value: T; readonly cachedAtMs: number } | undefined,
  nowMs: number,
) {
  if (separate) {
    return fresh(separate.cachedAtMs, nowMs) ? separate : undefined;
  }
  return value !== null &&
    value !== undefined &&
    cachedAtMs !== undefined &&
    fresh(cachedAtMs, nowMs)
    ? { value, cachedAtMs }
    : undefined;
}

function creditReadings(
  snapshot: ModelProviderSubscriptionUsageCache | undefined,
  cachedAtMs: number | undefined,
  nowMs: number,
) {
  const balance = creditReading(
    snapshot?.subscriptionCredits,
    cachedAtMs,
    snapshot?.separateBalance,
    nowMs,
  );
  const count = creditReading(
    snapshot?.subscriptionResetCredits,
    cachedAtMs,
    snapshot?.separateResetCount,
    nowMs,
  );
  const expiry = snapshot?.subscriptionResetCreditsNextExpiresAt;
  const deadline =
    snapshot?.resetCreditExpiryTrustedUntilMs ??
    (cachedAtMs !== undefined
      ? cachedAtMs + SUBSCRIPTION_USAGE_CACHE_TTL_MS
      : undefined);
  const detail =
    count?.value !== 0 &&
    expiry &&
    deadline !== undefined &&
    deadline > nowMs &&
    Date.parse(expiry) > nowMs
      ? { expiry, deadline }
      : undefined;
  return { balance, count, detail };
}

type CreditReadings = ReturnType<typeof creditReadings>;

// A cold or failed read still belongs to a provider with known capabilities.
// Clients use null for an unavailable balance and omission for no support.
function subscriptionCredits(
  provider: ModelProviderResponse,
  balance?: CreditReadings["balance"],
) {
  return provider.type === "codex-oauth-token"
    ? (balance?.value ?? null)
    : undefined;
}

function mergeBalance(
  current: CreditReadings["balance"],
  previous: CreditReadings["balance"],
) {
  if (!current) {
    return previous;
  }
  if (
    !current.value.unlimited &&
    current.value.balance === null &&
    previous?.value.unlimited === false &&
    previous.value.balance !== null
  ) {
    return previous;
  }
  return current;
}

function mergeCredits(
  provider: ModelProviderResponse,
  current: CreditReadings,
  previous: CreditReadings,
  quotaAtMs: number | undefined,
) {
  const balance = mergeBalance(current.balance, previous.balance);
  const count = current.count ?? previous.count;
  const detail =
    count?.value === 0 ? undefined : (current.detail ?? previous.detail);
  return {
    subscriptionCredits: subscriptionCredits(
      provider,
      balance?.cachedAtMs === quotaAtMs ? balance : undefined,
    ),
    separateBalance: balance?.cachedAtMs !== quotaAtMs ? balance : undefined,
    subscriptionResetCredits:
      count?.cachedAtMs === quotaAtMs ? count?.value : undefined,
    separateResetCount: count?.cachedAtMs !== quotaAtMs ? count : undefined,
    subscriptionResetCreditsNextExpiresAt: detail?.expiry ?? null,
    resetCreditExpiryTrustedUntilMs: detail?.deadline,
  };
}

interface SubscriptionRead {
  readonly provider: ModelProviderResponse;
  readonly previous?: StoredSubscriptionUsageCache;
  readonly observed?: ObservedSubscription;
  readonly nowMs: number;
  readonly retryAfterMs?: number;
}

export function subscriptionReadResult(args: SubscriptionRead) {
  const { provider, previous, observed, nowMs } = args;
  const prior =
    previous &&
    storedSubscriptionUsageCacheSchema.safeParse(previous.snapshot).data;
  const previousMs = previous?.cachedAt?.getTime();
  const usage = observed && mergeUsage(observed, prior, previousMs);
  const cachedAt = usage ? observed.cachedAt : previous?.cachedAt;
  const credits =
    observed &&
    mergeCredits(
      provider,
      creditReadings(observed.snapshot, observed.cachedAt.getTime(), nowMs),
      creditReadings(prior, previousMs, nowMs),
      cachedAt?.getTime(),
    );
  const snapshot = usage
    ? { ...observed.snapshot, ...credits, ...usage }
    : { ...retainUsageSnapshot(args, prior), ...credits };
  return { provider, cachedAt, snapshot, hasUsage: Boolean(usage) };
}

// A partial response can establish a new tier or a zero credit count
// without replacing the last good quota or moving its timestamp.
function retainUsageSnapshot(
  { previous, observed, retryAfterMs }: SubscriptionRead,
  prior: ModelProviderSubscriptionUsageCache | undefined,
): ModelProviderSubscriptionUsageCache {
  const planType = observed?.snapshot.planType;
  return {
    ...prior,
    antigravityQuotaRetryAfterMs:
      retryAfterMs ?? previous?.snapshot.antigravityQuotaRetryAfterMs,
    ...(planType ? { planType } : {}),
  };
}

function quotaFields(
  fiveHour: QuotaReading | undefined,
  weekly: QuotaReading | undefined,
) {
  const latest =
    fiveHour && weekly
      ? Math.max(fiveHour.cachedAtMs, weekly.cachedAtMs)
      : (fiveHour ?? weekly)?.cachedAtMs;
  return {
    subscriptionUsage:
      fiveHour || weekly
        ? { fiveHour: fiveHour?.value ?? null, weekly: weekly?.value ?? null }
        : null,
    subscriptionUsageCachedAt:
      latest !== undefined ? new Date(latest).toISOString() : null,
  };
}

// One account can cross its reset or TTL while another is loading. Project
// the whole list at the same instant, without retrying any provider reads.
export function subscriptionResponse(
  { provider, cachedAt, snapshot, hasUsage }: SubscriptionResult,
  nowMs: number,
): ModelProviderResponse {
  if (!snapshot) {
    return {
      ...provider,
      ...subscriptionResetFields(provider, nowMs),
      subscriptionCredits: subscriptionCredits(provider),
      subscriptionUsageCachedAt: null,
    };
  }
  const cachedAtMs = cachedAt?.getTime();
  const credits = creditReadings(snapshot, cachedAtMs, nowMs);
  return {
    ...provider,
    ...subscriptionResetFields(
      hasUsage && snapshot.subscriptionNextResetAt ? snapshot : provider,
      nowMs,
    ),
    ...quotaFields(
      quotaReading(snapshot, "fiveHour", cachedAtMs, nowMs, hasUsage),
      quotaReading(snapshot, "weekly", cachedAtMs, nowMs, hasUsage),
    ),
    subscriptionCredits: subscriptionCredits(provider, credits.balance),
    subscriptionResetCredits: credits.count?.value,
    subscriptionResetCreditsNextExpiresAt: credits.detail?.expiry ?? null,
  };
}
