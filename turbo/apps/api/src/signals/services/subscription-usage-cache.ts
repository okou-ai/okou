import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageSchema,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import type { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { number, object, string } from "zod";

import { accountResponse } from "./model-provider-account.service";
import type {
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  codexResetWindow,
  codexWindowPeriod,
  fixedWindowReset,
} from "./subscription-usage-windows";

type AccountRow = typeof modelProviderAccounts.$inferSelect;
type UsageWindow = NonNullable<
  NonNullable<ModelProviderResponse["subscriptionUsage"]>["fiveHour"]
>;

const PLAN_TYPE_MAX_LENGTH = 32;
const SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH = 64;
const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;
const CODEX_AUTH_RETRY_AFTER_MS = 60 * 60 * 1000;
export const CODEX_EARLY_REFRESH_COOLDOWN_MS = 24 * 60 * 60 * 1000;

const storedSubscriptionUsageCacheSchema = object({
  metadataObservedAtMs: number().optional(),
  antigravityQuotaRetryAfterMs: number().optional(),
  codexAuthRetryAfterMs: number().optional(),
  codexRefreshRequestedAtMs: number().optional(),
  codexEarlyRefreshRetryAfterMs: number().optional(),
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

function hasPercentage(
  window:
    Pick<UsageWindow, "remainingPercent" | "usedPercent"> | null | undefined,
): boolean {
  return (
    window !== null &&
    window !== undefined &&
    (window.remainingPercent !== null || window.usedPercent !== null)
  );
}

function fresh(observedAtMs: number | undefined, nowMs: number): boolean {
  return (
    observedAtMs !== undefined &&
    nowMs - observedAtMs < SUBSCRIPTION_USAGE_CACHE_TTL_MS
  );
}

function windowExpired(
  window: { readonly resetAt: string | null } | null | undefined,
  nowMs: number,
): boolean {
  return Boolean(window?.resetAt && Date.parse(window.resetAt) <= nowMs);
}

function liveWindow(
  window: UsageWindow | null | undefined,
  nowMs: number,
): UsageWindow | null {
  if (!window || windowExpired(window, nowMs)) {
    return null;
  }
  return window;
}

function serializeWindow(
  window: SubscriptionUsageWindowMetadata | null | undefined,
  nowMs: number,
): UsageWindow | null {
  if (!window) {
    return null;
  }
  if (window.resetAt !== null && window.resetAt.getTime() <= nowMs) {
    return null;
  }
  return {
    windowSeconds: window.windowSeconds,
    resetAt: window.resetAt?.toISOString() ?? null,
    usedPercent: window.usedPercent,
    remainingPercent: window.remainingPercent,
  };
}

export function storedSubscription(account: AccountRow) {
  const snapshot = account.subscriptionUsageCache
    ? storedSubscriptionUsageCacheSchema.safeParse(
        account.subscriptionUsageCache,
      ).data
    : undefined;
  return {
    account,
    snapshot,
    cachedAtMs: account.subscriptionUsageCachedAt?.getTime(),
  };
}

export type StoredSubscription = ReturnType<typeof storedSubscription>;

function freshQuota(stored: StoredSubscription, nowMs: number): boolean {
  const { snapshot, cachedAtMs } = stored;
  if (!fresh(cachedAtMs, nowMs)) {
    return false;
  }
  const fiveHour = snapshot?.subscriptionUsage?.fiveHour;
  const weekly = snapshot?.subscriptionUsage?.weekly;
  if (!hasPercentage(fiveHour) && !hasPercentage(weekly)) {
    return false;
  }
  return !windowExpired(fiveHour, nowMs) && !windowExpired(weekly, nowMs);
}

export function codexInitialAuthRejectedCache(
  nowMs: number,
): ModelProviderSubscriptionUsageCache {
  return {
    codexAuthRetryAfterMs: nowMs + CODEX_AUTH_RETRY_AFTER_MS,
    codexRefreshRequestedAtMs: nowMs,
  };
}

export function isCodexEarlyRefreshDue(
  cache: ModelProviderSubscriptionUsageCache | null | undefined,
  nowMs: number,
): boolean {
  const requestedAtMs = cache?.codexRefreshRequestedAtMs;
  if (typeof requestedAtMs !== "number" || !Number.isFinite(requestedAtMs)) {
    return false;
  }
  const retryAfterMs = cache?.codexEarlyRefreshRetryAfterMs;
  if (
    typeof retryAfterMs === "number" &&
    Number.isFinite(retryAfterMs) &&
    retryAfterMs > nowMs
  ) {
    return false;
  }
  return true;
}

export function subscriptionUsageDue(
  stored: StoredSubscription,
  nowMs: number,
  forceRefresh: boolean,
): boolean {
  const { account } = stored;
  if (account.needsReconnect) {
    return false;
  }
  if (forceRefresh) {
    return true;
  }
  if (
    account.type === "antigravity" &&
    (stored.snapshot?.antigravityQuotaRetryAfterMs ?? 0) > nowMs
  ) {
    return false;
  }
  if (
    account.type === "codex-oauth-token" &&
    (stored.snapshot?.codexAuthRetryAfterMs ?? 0) > nowMs
  ) {
    return false;
  }
  return !freshQuota(stored, nowMs);
}

function selectWindowReset(
  type: string,
  fiveHour: UsageWindow | null,
  weekly: UsageWindow | null,
) {
  if (type === "codex-oauth-token") {
    const reset = codexResetWindow(fiveHour, weekly);
    return {
      subscriptionResetPeriod: codexWindowPeriod(reset?.windowSeconds),
      subscriptionNextResetAt: reset?.resetAt ?? null,
    };
  }
  return (
    fixedWindowReset(fiveHour?.resetAt, weekly?.resetAt) ?? {
      subscriptionResetPeriod: null,
      subscriptionNextResetAt: null,
    }
  );
}

function accountResetFields(
  account: AccountRow,
  nowMs: number,
  fiveHour: UsageWindow | null = null,
  weekly: UsageWindow | null = null,
) {
  if (
    account.subscriptionNextResetAt &&
    account.subscriptionNextResetAt.getTime() > nowMs
  ) {
    return {
      subscriptionResetPeriod: account.subscriptionResetPeriod,
      subscriptionNextResetAt: account.subscriptionNextResetAt.toISOString(),
    };
  }
  return selectWindowReset(
    account.type,
    liveWindow(fiveHour, nowMs),
    liveWindow(weekly, nowMs),
  );
}

function boundedText(
  value: string | null | undefined,
  maxLength: number,
): string | undefined {
  const trimmed = value?.trim();
  return trimmed && trimmed.length <= maxLength ? trimmed : undefined;
}

function persistedResetColumns(
  reset:
    | {
        readonly subscriptionResetPeriod: string | null;
        readonly subscriptionNextResetAt: string | null;
      }
    | undefined,
) {
  if (!reset) {
    return {};
  }
  return {
    subscriptionResetPeriod:
      boundedText(
        reset.subscriptionResetPeriod,
        SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH,
      ) ?? null,
    subscriptionNextResetAt: reset.subscriptionNextResetAt
      ? new Date(reset.subscriptionNextResetAt)
      : null,
  };
}

// Keep every published quota timestamp strictly monotonic across same-ms or
// slightly behind forced reads so waiting callers can observe publication.
function publishedAt(prior: Date | null, startedAtMs: number): Date {
  if (!prior) {
    return new Date(startedAtMs);
  }
  return new Date(Math.max(startedAtMs, prior.getTime() + 1));
}

function subscriptionCreditsField(
  providerType: string,
  credits: ModelProviderResponse["subscriptionCredits"],
) {
  return providerType === "codex-oauth-token" ? (credits ?? null) : undefined;
}

function carryExhaustedWindow(
  prior: UsageWindow | null | undefined,
  nowMs: number,
): UsageWindow | null {
  if (
    prior &&
    prior.remainingPercent === 0 &&
    prior.resetAt !== null &&
    Date.parse(prior.resetAt) > nowMs
  ) {
    return prior;
  }
  return null;
}

function resolveWindow(
  observed: UsageWindow | null,
  prior: UsageWindow | null | undefined,
  nowMs: number,
): UsageWindow | null {
  if (hasPercentage(observed)) {
    return observed;
  }
  return carryExhaustedWindow(prior, nowMs) ?? observed;
}

export interface ObservedSubscription {
  readonly snapshot: ModelProviderSubscriptionUsageCache;
  readonly usage: SubscriptionUsageMetadata | null | undefined;
  readonly startedAtMs: number;
}

type StoredSnapshot = ReturnType<typeof storedSubscription>["snapshot"];

function identityFields(
  observed: ModelProviderSubscriptionUsageCache,
  prior: StoredSnapshot,
  planType: string | undefined,
) {
  return {
    accountEmail: observed.accountEmail ?? prior?.accountEmail ?? null,
    workspaceName: observed.workspaceName ?? prior?.workspaceName ?? null,
    planType: planType ?? prior?.planType ?? null,
  };
}

function resetFromWindows(
  account: AccountRow,
  fiveHour: UsageWindow | null,
  weekly: UsageWindow | null,
  nowMs: number,
) {
  const liveFiveHour = liveWindow(fiveHour, nowMs);
  const liveWeekly = liveWindow(weekly, nowMs);
  if (liveFiveHour?.resetAt || liveWeekly?.resetAt) {
    return selectWindowReset(account.type, liveFiveHour, liveWeekly);
  }
  return undefined;
}

function isPresent<T>(value: T | null | undefined): value is T {
  return value !== null && value !== undefined;
}

function codexResetCreditExpiry(
  resetCredits: number | null,
  expiry: string | null | undefined,
): string | null {
  return resetCredits === 0 ? null : (expiry ?? null);
}

function preservedCodexCredits(
  prior: StoredSnapshot,
  observedExpiry: string | null | undefined,
) {
  const resetCredits = prior?.subscriptionResetCredits ?? null;
  return {
    subscriptionCredits: prior?.subscriptionCredits ?? null,
    subscriptionResetCredits: resetCredits,
    subscriptionResetCreditsNextExpiresAt: codexResetCreditExpiry(
      resetCredits,
      observedExpiry ?? prior?.subscriptionResetCreditsNextExpiresAt,
    ),
    metadataObservedAtMs: prior?.metadataObservedAtMs,
  };
}

function metadataOnlyCredits(ctx: CacheUpdateContext) {
  const { account, observed, prior } = ctx;
  if (account.type !== "codex-oauth-token") {
    return {
      subscriptionCredits: undefined,
      subscriptionResetCredits: null,
      subscriptionResetCreditsNextExpiresAt: null,
      metadataObservedAtMs: undefined,
    };
  }
  const { snapshot, startedAtMs } = observed;
  if (
    isPresent(snapshot.subscriptionCredits) ||
    isPresent(snapshot.subscriptionResetCredits)
  ) {
    const resetCredits = snapshot.subscriptionResetCredits ?? null;
    return {
      subscriptionCredits: snapshot.subscriptionCredits ?? null,
      subscriptionResetCredits: resetCredits,
      subscriptionResetCreditsNextExpiresAt: codexResetCreditExpiry(
        resetCredits,
        snapshot.subscriptionResetCreditsNextExpiresAt,
      ),
      metadataObservedAtMs: startedAtMs,
    };
  }
  const priorObservedAtMs =
    prior?.metadataObservedAtMs ?? account.subscriptionUsageCachedAt?.getTime();
  if (fresh(priorObservedAtMs, startedAtMs)) {
    return preservedCodexCredits(
      prior,
      snapshot.subscriptionResetCreditsNextExpiresAt,
    );
  }
  const freshExpiry = snapshot.subscriptionResetCreditsNextExpiresAt ?? null;
  return {
    subscriptionCredits: null,
    subscriptionResetCredits: null,
    subscriptionResetCreditsNextExpiresAt: freshExpiry,
    metadataObservedAtMs: freshExpiry
      ? startedAtMs
      : prior?.metadataObservedAtMs,
  };
}

interface CacheUpdateContext {
  readonly account: AccountRow;
  readonly prior: StoredSnapshot;
  readonly readId: string;
  readonly observed: ObservedSubscription;
  readonly obsFiveHour: UsageWindow | null;
  readonly obsWeekly: UsageWindow | null;
  readonly planType: string | undefined;
  readonly nowMs: number;
}

function measuredQuotaUpdate(ctx: CacheUpdateContext) {
  const { account, prior, observed, planType, nowMs } = ctx;
  const fiveHour = resolveWindow(
    ctx.obsFiveHour,
    prior?.subscriptionUsage?.fiveHour,
    nowMs,
  );
  const weekly = resolveWindow(
    ctx.obsWeekly,
    prior?.subscriptionUsage?.weekly,
    nowMs,
  );
  const reset =
    resetFromWindows(account, fiveHour, weekly, nowMs) ??
    accountResetFields(account, nowMs);
  const resetCredits = observed.snapshot.subscriptionResetCredits ?? null;
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...identityFields(observed.snapshot, prior, planType),
    ...reset,
    subscriptionUsage: { fiveHour, weekly },
    subscriptionCredits: subscriptionCreditsField(
      account.type,
      observed.snapshot.subscriptionCredits,
    ),
    subscriptionResetCredits: resetCredits,
    subscriptionResetCreditsNextExpiresAt: codexResetCreditExpiry(
      resetCredits,
      observed.snapshot.subscriptionResetCreditsNextExpiresAt,
    ),
    lastAttemptId: ctx.readId,
  };
  return {
    planType,
    ...persistedResetColumns(reset),
    subscriptionUsageCache,
    subscriptionUsageCachedAt: publishedAt(
      account.subscriptionUsageCachedAt,
      observed.startedAtMs,
    ),
  };
}

function metadataOnlyUpdate(ctx: CacheUpdateContext) {
  const { account, prior, observed, planType, nowMs } = ctx;
  const observedReset = resetFromWindows(
    account,
    ctx.obsFiveHour,
    ctx.obsWeekly,
    nowMs,
  );
  const reset =
    observedReset ??
    (observed.usage ? accountResetFields(account, nowMs) : undefined);
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...prior,
    ...identityFields(observed.snapshot, prior, planType),
    ...reset,
    ...metadataOnlyCredits(ctx),
    // A 200 response clears any prior Antigravity 403 or Codex 401 recovery state.
    antigravityQuotaRetryAfterMs: undefined,
    codexAuthRetryAfterMs: undefined,
    codexRefreshRequestedAtMs: undefined,
    codexEarlyRefreshRetryAfterMs: undefined,
    lastAttemptId: ctx.readId,
  };
  return {
    planType,
    ...persistedResetColumns(reset),
    subscriptionUsageCache,
    subscriptionUsageCachedAt: account.subscriptionUsageCachedAt,
  };
}

function failedCodexAuthRecoveryFields(
  prior: StoredSnapshot,
  nowMs: number,
  codexAuthRejected: boolean,
) {
  if (!codexAuthRejected) {
    return {};
  }
  const earlyRefreshSuppressed =
    (prior?.codexEarlyRefreshRetryAfterMs ?? 0) > nowMs;
  return {
    codexAuthRetryAfterMs: nowMs + CODEX_AUTH_RETRY_AFTER_MS,
    codexRefreshRequestedAtMs: earlyRefreshSuppressed
      ? undefined
      : (prior?.codexRefreshRequestedAtMs ?? nowMs),
    codexEarlyRefreshRetryAfterMs: earlyRefreshSuppressed
      ? prior?.codexEarlyRefreshRetryAfterMs
      : undefined,
  };
}

export function subscriptionCacheUpdate(args: {
  readonly account: AccountRow;
  readonly readId: string;
  readonly observed?: ObservedSubscription;
  readonly nowMs: number;
  readonly retryAfterMs?: number;
  readonly codexAuthRejected?: boolean;
}) {
  const { account, observed, nowMs } = args;
  const { snapshot: prior } = storedSubscription(account);

  // A failed attempt clears the claim and records lastAttemptId without
  // overwriting the last good snapshot or its timestamp.
  if (!observed) {
    return {
      subscriptionUsageCache: {
        ...prior,
        lastAttemptId: args.readId,
        antigravityQuotaRetryAfterMs:
          args.retryAfterMs ?? prior?.antigravityQuotaRetryAfterMs,
        ...failedCodexAuthRecoveryFields(
          prior,
          nowMs,
          args.codexAuthRejected === true,
        ),
      },
      subscriptionUsageCachedAt: account.subscriptionUsageCachedAt,
    };
  }

  const obsFiveHour = serializeWindow(
    observed.usage?.fiveHour,
    observed.startedAtMs,
  );
  const obsWeekly = serializeWindow(
    observed.usage?.weekly,
    observed.startedAtMs,
  );
  const planType = boundedText(
    observed.snapshot.planType,
    PLAN_TYPE_MAX_LENGTH,
  );
  const ctx: CacheUpdateContext = {
    account,
    prior,
    readId: args.readId,
    observed,
    obsFiveHour,
    obsWeekly,
    planType,
    nowMs,
  };
  if (hasPercentage(obsFiveHour) || hasPercentage(obsWeekly)) {
    return measuredQuotaUpdate(ctx);
  }
  // Non-quota metadata (e.g. Codex credits-only, Claude plan-only, or
  // reset-only) updates those fields without advancing quota freshness.
  return metadataOnlyUpdate(ctx);
}

function visibleUsageWindow(
  window: UsageWindow | null | undefined,
  quotaFresh: boolean,
  ttlFresh: boolean,
  nowMs: number,
): UsageWindow | null {
  const live = liveWindow(window, nowMs);
  if (!live) {
    return null;
  }
  if (quotaFresh) {
    return live;
  }
  return live.remainingPercent === 0 && (live.resetAt !== null || ttlFresh)
    ? live
    : null;
}

function visibleCredits(
  accountType: string,
  snapshot: StoredSnapshot,
  cachedAtMs: number | undefined,
  nowMs: number,
) {
  const creditsFresh = fresh(
    snapshot?.metadataObservedAtMs ?? cachedAtMs,
    nowMs,
  );
  const rawExpiry = snapshot?.subscriptionResetCreditsNextExpiresAt ?? null;
  const expiry =
    creditsFresh &&
    snapshot?.subscriptionResetCredits !== 0 &&
    rawExpiry !== null &&
    Date.parse(rawExpiry) > nowMs
      ? rawExpiry
      : null;
  return {
    subscriptionCredits: subscriptionCreditsField(
      accountType,
      creditsFresh ? snapshot?.subscriptionCredits : null,
    ),
    subscriptionResetCredits: creditsFresh
      ? (snapshot?.subscriptionResetCredits ?? undefined)
      : undefined,
    subscriptionResetCreditsNextExpiresAt: expiry,
  };
}

function responseProfileFields(
  account: AccountRow,
  provider: ModelProviderResponse,
  snapshot: StoredSnapshot,
  quotaFresh: boolean,
) {
  return {
    accountEmail:
      (quotaFresh ? snapshot?.accountEmail : undefined) ??
      provider.accountEmail,
    workspaceName:
      (quotaFresh ? snapshot?.workspaceName : undefined) ??
      provider.workspaceName,
    planType:
      account.planType ?? (quotaFresh ? snapshot?.planType : undefined) ?? null,
  };
}

export function subscriptionResponse(
  stored: StoredSubscription,
  allowUsage: boolean,
  nowMs: number,
): ModelProviderResponse {
  const { account, snapshot, cachedAtMs } = stored;
  const provider = accountResponse(account);
  if (account.needsReconnect) {
    return {
      ...provider,
      ...accountResetFields(account, nowMs),
      subscriptionCredits: subscriptionCreditsField(account.type, null),
      subscriptionUsageCachedAt: null,
    };
  }

  const ttlFresh = fresh(cachedAtMs, nowMs);
  const quotaFresh = allowUsage && ttlFresh;
  const fiveHour = visibleUsageWindow(
    snapshot?.subscriptionUsage?.fiveHour,
    quotaFresh,
    ttlFresh,
    nowMs,
  );
  const weekly = visibleUsageWindow(
    snapshot?.subscriptionUsage?.weekly,
    quotaFresh,
    ttlFresh,
    nowMs,
  );
  const hasVisibleUsage = hasPercentage(fiveHour) || hasPercentage(weekly);

  return {
    ...provider,
    ...responseProfileFields(account, provider, snapshot, quotaFresh),
    ...accountResetFields(
      account,
      nowMs,
      snapshot?.subscriptionUsage?.fiveHour,
      snapshot?.subscriptionUsage?.weekly,
    ),
    subscriptionUsage: hasVisibleUsage ? { fiveHour, weekly } : null,
    subscriptionUsageCachedAt:
      hasVisibleUsage && cachedAtMs !== undefined
        ? new Date(cachedAtMs).toISOString()
        : null,
    ...visibleCredits(account.type, snapshot, cachedAtMs, nowMs),
  };
}
