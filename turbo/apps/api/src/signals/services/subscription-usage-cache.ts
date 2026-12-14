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
  SubscriptionModelUsageWindowMetadata,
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
type ModelUsageWindow = NonNullable<
  NonNullable<ModelProviderResponse["subscriptionUsage"]>["modelWindows"]
>[number];

const PLAN_TYPE_MAX_LENGTH = 32;
const SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH = 64;
const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;
const USAGE_AUTH_RETRY_AFTER_MS = 60 * 60 * 1000;

const storedSubscriptionUsageCacheSchema = object({
  metadataObservedAtMs: number().optional(),
  usageRetryAfterMs: number().optional(),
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

function liveWindow<T extends UsageWindow>(
  window: T | null | undefined,
  nowMs: number,
): T | null {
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

function serializeModelWindows(
  windows: readonly SubscriptionModelUsageWindowMetadata[] | undefined,
  nowMs: number,
): ModelUsageWindow[] {
  if (!windows?.length) {
    return [];
  }
  const serialized: ModelUsageWindow[] = [];
  for (const window of windows) {
    const base = serializeWindow(window, nowMs);
    if (base) {
      serialized.push({
        key: window.key,
        label: window.label,
        ...base,
      });
    }
  }
  return serialized;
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
  const modelWindows = snapshot?.subscriptionUsage?.modelWindows ?? [];
  if (
    !hasPercentage(fiveHour) &&
    !hasPercentage(weekly) &&
    !modelWindows.some(hasPercentage)
  ) {
    return false;
  }
  return (
    !windowExpired(fiveHour, nowMs) &&
    !windowExpired(weekly, nowMs) &&
    !modelWindows.some((window) => {
      return windowExpired(window, nowMs);
    })
  );
}

export function usageAuthRetryAfterMs(nowMs: number): number {
  return nowMs + USAGE_AUTH_RETRY_AFTER_MS;
}

function liveWindowResetMs(
  window: { readonly resetAt: string | null } | null | undefined,
  nowMs: number,
): number | undefined {
  if (!window?.resetAt) {
    return undefined;
  }
  const resetMs = Date.parse(window.resetAt);
  return Number.isFinite(resetMs) && resetMs > nowMs ? resetMs : undefined;
}

function earliestLiveResetMs(
  usage: NonNullable<StoredSnapshot>["subscriptionUsage"],
  nowMs: number,
  upperBoundMs: number,
): number {
  let nextCheckAtMs = upperBoundMs;
  const windows = [
    usage?.fiveHour,
    usage?.weekly,
    ...(usage?.modelWindows ?? []),
  ];
  for (const window of windows) {
    const resetMs = liveWindowResetMs(window, nowMs);
    if (resetMs !== undefined && resetMs < nextCheckAtMs) {
      nextCheckAtMs = resetMs;
    }
  }
  return nextCheckAtMs;
}

/**
 * Compute the next epoch-ms timestamp when an account's subscription usage
 * becomes eligible for collection again, combining active pendingRead leases,
 * usageRetryAfterMs cooldowns, the 5-minute freshness TTL, and the earliest
 * live quota window resetAt.
 */
export function nextSubscriptionUsageCheckAtMs(
  stored: StoredSubscription,
  nowMs: number,
): number {
  const pendingExpiresAtMs =
    stored.account.subscriptionUsageCache?.pendingRead?.expiresAtMs;
  if (pendingExpiresAtMs !== undefined && pendingExpiresAtMs > nowMs) {
    return pendingExpiresAtMs;
  }
  const retryAfterMs = stored.snapshot?.usageRetryAfterMs;
  if (retryAfterMs !== undefined && retryAfterMs > nowMs) {
    return retryAfterMs;
  }
  if (freshQuota(stored, nowMs) && stored.cachedAtMs !== undefined) {
    return earliestLiveResetMs(
      stored.snapshot?.subscriptionUsage,
      nowMs,
      stored.cachedAtMs + SUBSCRIPTION_USAGE_CACHE_TTL_MS,
    );
  }
  return nowMs;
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
  if ((stored.snapshot?.usageRetryAfterMs ?? 0) > nowMs) {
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

function carryExhaustedWindow<T extends UsageWindow>(
  prior: T | null | undefined,
  nowMs: number,
): T | null {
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

function resolveModelWindows(
  observed: readonly ModelUsageWindow[],
  prior: readonly ModelUsageWindow[] | undefined,
  nowMs: number,
): ModelUsageWindow[] {
  const priorByKey = new Map(
    (prior ?? []).map((window) => {
      return [window.key, window] as const;
    }),
  );
  const resolved: ModelUsageWindow[] = [];
  const seenKeys = new Set<string>();

  for (const window of observed) {
    seenKeys.add(window.key);
    if (hasPercentage(window)) {
      resolved.push(window);
      continue;
    }
    resolved.push(
      carryExhaustedWindow(priorByKey.get(window.key), nowMs) ?? window,
    );
  }

  for (const priorWindow of prior ?? []) {
    if (seenKeys.has(priorWindow.key)) {
      continue;
    }
    const carried = carryExhaustedWindow(priorWindow, nowMs);
    if (carried) {
      resolved.push(carried);
    }
  }

  return resolved;
}

export interface ObservedSubscription {
  readonly snapshot: ModelProviderSubscriptionUsageCache;
  readonly usage: SubscriptionUsageMetadata | null | undefined;
  readonly startedAtMs: number;
  readonly preserveLiveResetCreditExpiry?: boolean;
  readonly preserveUncorroboratedCredits?: boolean;
  readonly displayOnly?: boolean;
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

function liveFutureExpiry(
  expiry: string | null | undefined,
  nowMs: number,
): string | null {
  if (!expiry) {
    return null;
  }
  const parsedMs = Date.parse(expiry);
  return Number.isFinite(parsedMs) && parsedMs > nowMs ? expiry : null;
}

function codexResetCreditExpiry(
  resetCredits: number | null,
  expiry: string | null | undefined,
  priorExpiry?: string | null,
  preserveLivePriorExpiry = false,
  nowMs = 0,
): string | null {
  if (resetCredits === 0) {
    return null;
  }
  if (expiry !== null && expiry !== undefined) {
    return expiry;
  }
  if (preserveLivePriorExpiry && resetCredits !== null && resetCredits > 0) {
    return liveFutureExpiry(priorExpiry, nowMs);
  }
  return null;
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
  const { account, observed, prior, nowMs } = ctx;
  if (account.type !== "codex-oauth-token") {
    return {
      subscriptionCredits: undefined,
      subscriptionResetCredits: null,
      subscriptionResetCreditsNextExpiresAt: null,
      metadataObservedAtMs: undefined,
    };
  }
  const { snapshot, startedAtMs } = observed;
  const priorObservedAtMs = priorMetadataTimestampMs(ctx);
  const preserveUncorroborated =
    observed.preserveUncorroboratedCredits === true;
  if (
    isPresent(snapshot.subscriptionCredits) ||
    isPresent(snapshot.subscriptionResetCredits)
  ) {
    const creditsOmitted =
      preserveUncorroborated && snapshot.subscriptionCredits === undefined;
    const resetCreditsOmitted =
      preserveUncorroborated && snapshot.subscriptionResetCredits === undefined;
    const canCarryPrior = fresh(priorObservedAtMs, nowMs);
    const subscriptionCredits = creditsOmitted
      ? carryOrNull(prior?.subscriptionCredits, canCarryPrior)
      : (snapshot.subscriptionCredits ?? null);
    const resetCredits = resetCreditsOmitted
      ? carryOrNull(prior?.subscriptionResetCredits, canCarryPrior)
      : (snapshot.subscriptionResetCredits ?? null);
    return {
      subscriptionCredits,
      subscriptionResetCredits: resetCredits,
      subscriptionResetCreditsNextExpiresAt: codexResetCreditExpiry(
        resetCredits,
        snapshot.subscriptionResetCreditsNextExpiresAt,
        prior?.subscriptionResetCreditsNextExpiresAt,
        observed.preserveLiveResetCreditExpiry === true || resetCreditsOmitted,
        nowMs,
      ),
      metadataObservedAtMs: startedAtMs,
    };
  }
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
  readonly obsModelWindows: readonly ModelUsageWindow[];
  readonly planType: string | undefined;
  readonly nowMs: number;
}

function displayOnlyQuotaUpdate(
  ctx: CacheUpdateContext,
  fiveHour: UsageWindow | null,
  weekly: UsageWindow | null,
  modelWindows: ModelUsageWindow[],
) {
  const { account, prior, observed } = ctx;
  // HTTP 200 corroborated on exact bound credentials without a verified body:
  // update only expiring display windows while preserving durable DB columns
  // and authoritative credit/reset-credit freshness metadata. Use 0 when no
  // prior metadata timestamp exists so cold display-only writes never make
  // credit metadata appear fresh via subscriptionUsageCachedAt.
  const priorMetadataObservedAtMs =
    prior?.metadataObservedAtMs ??
    account.subscriptionUsageCachedAt?.getTime() ??
    0;
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...prior,
    metadataObservedAtMs: priorMetadataObservedAtMs,
    subscriptionUsage: {
      fiveHour,
      weekly,
      ...(modelWindows.length > 0 ? { modelWindows } : {}),
    },
    usageRetryAfterMs: undefined,
    lastAttemptId: ctx.readId,
  };
  return {
    subscriptionUsageCache,
    subscriptionUsageCachedAt: publishedAt(
      account.subscriptionUsageCachedAt,
      observed.startedAtMs,
    ),
  };
}

function priorMetadataTimestampMs(ctx: CacheUpdateContext): number | undefined {
  return (
    ctx.prior?.metadataObservedAtMs ??
    ctx.account.subscriptionUsageCachedAt?.getTime()
  );
}

function carryOrNull<T>(
  priorValue: T | null | undefined,
  canCarry: boolean,
): T | null {
  return canCarry ? (priorValue ?? null) : null;
}

function resolveMeasuredCreditFields(ctx: CacheUpdateContext) {
  const { account, prior, observed, nowMs } = ctx;
  const preserveUncorroborated =
    observed.preserveUncorroboratedCredits === true;
  const creditsOmitted =
    preserveUncorroborated &&
    observed.snapshot.subscriptionCredits === undefined;
  const resetCreditsOmitted =
    preserveUncorroborated &&
    observed.snapshot.subscriptionResetCredits === undefined;
  const bothOmitted = creditsOmitted && resetCreditsOmitted;
  const priorMetaMs = priorMetadataTimestampMs(ctx);
  const canCarryPrior = bothOmitted || fresh(priorMetaMs, nowMs);
  const resolvedCredits = creditsOmitted
    ? carryOrNull(prior?.subscriptionCredits, canCarryPrior)
    : observed.snapshot.subscriptionCredits;
  const resetCredits = resetCreditsOmitted
    ? carryOrNull(prior?.subscriptionResetCredits, canCarryPrior)
    : (observed.snapshot.subscriptionResetCredits ?? null);
  const priorMetadataObservedAtMs =
    account.type === "codex-oauth-token" && bothOmitted
      ? (priorMetaMs ?? 0)
      : undefined;
  return {
    priorMetadataObservedAtMs,
    subscriptionCredits: subscriptionCreditsField(
      account.type,
      resolvedCredits,
    ),
    subscriptionResetCredits: resetCredits,
    subscriptionResetCreditsNextExpiresAt: codexResetCreditExpiry(
      resetCredits,
      observed.snapshot.subscriptionResetCreditsNextExpiresAt,
      prior?.subscriptionResetCreditsNextExpiresAt,
      observed.preserveLiveResetCreditExpiry === true || resetCreditsOmitted,
      nowMs,
    ),
  };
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
  const modelWindows = resolveModelWindows(
    ctx.obsModelWindows,
    prior?.subscriptionUsage?.modelWindows,
    nowMs,
  );
  if (observed.displayOnly) {
    return displayOnlyQuotaUpdate(ctx, fiveHour, weekly, modelWindows);
  }

  const reset =
    resetFromWindows(account, fiveHour, weekly, nowMs) ??
    accountResetFields(account, nowMs);
  const credits = resolveMeasuredCreditFields(ctx);
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...identityFields(observed.snapshot, prior, planType),
    ...reset,
    ...(credits.priorMetadataObservedAtMs !== undefined
      ? { metadataObservedAtMs: credits.priorMetadataObservedAtMs }
      : {}),
    subscriptionUsage: {
      fiveHour,
      weekly,
      ...(modelWindows.length > 0 ? { modelWindows } : {}),
    },
    subscriptionCredits: credits.subscriptionCredits,
    subscriptionResetCredits: credits.subscriptionResetCredits,
    subscriptionResetCreditsNextExpiresAt:
      credits.subscriptionResetCreditsNextExpiresAt,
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
  if (observed.displayOnly) {
    return {
      subscriptionUsageCache: {
        ...prior,
        lastAttemptId: ctx.readId,
      },
      subscriptionUsageCachedAt: account.subscriptionUsageCachedAt,
    };
  }
  const observedReset = resetFromWindows(
    account,
    ctx.obsFiveHour,
    ctx.obsWeekly,
    nowMs,
  );
  const reset =
    observedReset ??
    (observed.usage ? accountResetFields(account, nowMs) : undefined);
  const credits = metadataOnlyCredits(ctx);
  const resolvedResetCredits = credits.subscriptionResetCredits;
  const resolvedExpiry =
    observed.preserveLiveResetCreditExpiry === true &&
    resolvedResetCredits !== null &&
    resolvedResetCredits > 0 &&
    credits.subscriptionResetCreditsNextExpiresAt === null
      ? liveFutureExpiry(prior?.subscriptionResetCreditsNextExpiresAt, nowMs)
      : credits.subscriptionResetCreditsNextExpiresAt;
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...prior,
    ...identityFields(observed.snapshot, prior, planType),
    ...reset,
    ...credits,
    subscriptionResetCreditsNextExpiresAt: resolvedExpiry,
    // A 200 response clears any prior usage retry-after cooldown.
    usageRetryAfterMs: undefined,
    lastAttemptId: ctx.readId,
  };
  return {
    planType,
    ...persistedResetColumns(reset),
    subscriptionUsageCache,
    subscriptionUsageCachedAt: account.subscriptionUsageCachedAt,
  };
}

export function subscriptionCacheUpdate(args: {
  readonly account: AccountRow;
  readonly readId: string;
  readonly observed?: ObservedSubscription;
  readonly nowMs: number;
  readonly usageRetryAfterMs?: number;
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
        usageRetryAfterMs: args.usageRetryAfterMs ?? prior?.usageRetryAfterMs,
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
  const obsModelWindows = serializeModelWindows(
    observed.usage?.modelWindows,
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
    obsModelWindows,
    planType,
    nowMs,
  };
  if (
    hasPercentage(obsFiveHour) ||
    hasPercentage(obsWeekly) ||
    obsModelWindows.some(hasPercentage)
  ) {
    return measuredQuotaUpdate(ctx);
  }
  // Non-quota metadata (e.g. Codex credits-only, Claude plan-only, or
  // reset-only) updates those fields without advancing quota freshness.
  return metadataOnlyUpdate(ctx);
}

function visibleUsageWindow<T extends UsageWindow>(
  window: T | null | undefined,
  quotaFresh: boolean,
  ttlFresh: boolean,
  nowMs: number,
): T | null {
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
  const modelWindows = (snapshot?.subscriptionUsage?.modelWindows ?? [])
    .map((window) => {
      return visibleUsageWindow(window, quotaFresh, ttlFresh, nowMs);
    })
    .filter((window): window is ModelUsageWindow => {
      return window !== null;
    });
  const hasVisibleUsage =
    hasPercentage(fiveHour) ||
    hasPercentage(weekly) ||
    modelWindows.some(hasPercentage);

  return {
    ...provider,
    ...responseProfileFields(account, provider, snapshot, quotaFresh),
    ...accountResetFields(
      account,
      nowMs,
      snapshot?.subscriptionUsage?.fiveHour,
      snapshot?.subscriptionUsage?.weekly,
    ),
    subscriptionUsage: hasVisibleUsage
      ? {
          fiveHour,
          weekly,
          ...(modelWindows.length > 0 ? { modelWindows } : {}),
        }
      : null,
    subscriptionUsageCachedAt:
      hasVisibleUsage && cachedAtMs !== undefined
        ? new Date(cachedAtMs).toISOString()
        : null,
    ...visibleCredits(account.type, snapshot, cachedAtMs, nowMs),
  };
}
