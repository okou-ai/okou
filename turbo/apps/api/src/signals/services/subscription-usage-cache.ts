import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageSchema,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import type { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { number, object, string } from "zod";

import type { activeUsageBackoff } from "./subscription-usage-backoff";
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
export const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;

const storedSubscriptionUsageCacheSchema = object({
  metadataObservedAtMs: number().optional(),
  lastUsageRequestAtMs: number().optional(),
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
  resetCreditExpiryTrustedUntilMs: number().optional(),
  resetCreditExpiryRetryAfterMs: number().optional(),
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

function freshQuota(
  stored: Pick<StoredSubscription, "snapshot" | "cachedAtMs">,
  nowMs: number,
): boolean {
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

export function readInProgress(account: AccountRow, nowMs: number) {
  return (
    (account.subscriptionUsageCache?.pendingRead?.expiresAtMs ?? 0) > nowMs
  );
}

export function subscriptionUsageDue(
  stored: StoredSubscription,
  nowMs: number,
  forceRefresh: boolean,
): boolean {
  const { account } = stored;
  if (account.type === "claude-code-oauth-token" || account.needsReconnect) {
    return false;
  }
  if (forceRefresh) {
    return true;
  }
  if ((stored.snapshot?.usageRetryAfterMs ?? 0) > nowMs) {
    return false;
  }
  // A concurrent API caller can still join an ongoing read. A Guest claim
  // has no pendingRead because it publishes through the passive webhook.
  return (
    !freshQuota(stored, nowMs) &&
    (readInProgress(account, nowMs) ||
      !fresh(stored.snapshot?.lastUsageRequestAtMs, nowMs))
  );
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
    account.type !== "claude-code-oauth-token" &&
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

// `expiry === null` clears expiry (read observed no live expiry);
// `expiry === undefined` means this read did not fetch expiry details, so a
// live future prior expiry is preserved while reset credits remain available.
function codexResetCreditExpiry(
  resetCredits: number | null,
  expiry: string | null | undefined,
  priorExpiry?: string | null,
  nowMs = 0,
): string | null {
  if (resetCredits === 0) {
    return null;
  }
  if (expiry !== undefined) {
    return expiry;
  }
  return resetCredits !== null && resetCredits > 0
    ? liveFutureExpiry(priorExpiry, nowMs)
    : null;
}

/**
 * Trust covers only the exact expiry it was granted for, so a zero credit count
 * or a later replacement ends it. The provider deadline outlives both.
 */
function resetCreditExpiryDeadlines(
  observed: ModelProviderSubscriptionUsageCache,
  prior: StoredSnapshot,
  storedExpiry: string | null,
) {
  const source =
    observed.resetCreditExpiryTrustedUntilMs === undefined ? prior : observed;
  return {
    resetCreditExpiryTrustedUntilMs:
      (source?.subscriptionResetCreditsNextExpiresAt ?? null) === storedExpiry
        ? source?.resetCreditExpiryTrustedUntilMs
        : undefined,
    resetCreditExpiryRetryAfterMs:
      observed.resetCreditExpiryRetryAfterMs ??
      prior?.resetCreditExpiryRetryAfterMs,
  };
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
  const { account, observed, prior, planType, nowMs } = ctx;
  if (account.type === "antigravity") {
    return {
      subscriptionCredits: undefined,
      subscriptionResetCredits: null,
      subscriptionResetCreditsNextExpiresAt: null,
      metadataObservedAtMs:
        planType !== undefined
          ? Math.max(prior?.metadataObservedAtMs ?? 0, observed.startedAtMs)
          : prior?.metadataObservedAtMs,
    };
  }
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
        prior?.subscriptionResetCreditsNextExpiresAt,
        nowMs,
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
  readonly obsModelWindows: readonly ModelUsageWindow[];
  readonly planType: string | undefined;
  readonly nowMs: number;
  readonly backoff: ReturnType<typeof activeUsageBackoff>;
}

function measuredQuotaUpdate(ctx: CacheUpdateContext) {
  const { account, observed, planType, nowMs } = ctx;
  // An exhausted shared week from a previous Claude report masks model quotas.
  const prior =
    account.type === "claude-code-oauth-token" ? undefined : ctx.prior;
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
  const reset =
    resetFromWindows(account, fiveHour, weekly, nowMs) ??
    accountResetFields(account, nowMs);
  const resetCredits = observed.snapshot.subscriptionResetCredits ?? null;
  const resetCreditsNextExpiresAt = codexResetCreditExpiry(
    resetCredits,
    observed.snapshot.subscriptionResetCreditsNextExpiresAt,
    prior?.subscriptionResetCreditsNextExpiresAt,
    nowMs,
  );
  const antigravityMetadataObservedAtMs =
    account.type === "antigravity"
      ? planType !== undefined
        ? Math.max(prior?.metadataObservedAtMs ?? 0, observed.startedAtMs)
        : prior?.metadataObservedAtMs
      : undefined;
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...identityFields(observed.snapshot, prior, planType),
    lastUsageRequestAtMs: ctx.prior?.lastUsageRequestAtMs,
    ...ctx.backoff,
    ...reset,
    ...(antigravityMetadataObservedAtMs !== undefined
      ? { metadataObservedAtMs: antigravityMetadataObservedAtMs }
      : {}),
    subscriptionUsage: {
      fiveHour,
      weekly,
      ...(modelWindows.length > 0 ? { modelWindows } : {}),
    },
    subscriptionCredits: subscriptionCreditsField(
      account.type,
      observed.snapshot.subscriptionCredits,
    ),
    subscriptionResetCredits: resetCredits,
    subscriptionResetCreditsNextExpiresAt: resetCreditsNextExpiresAt,
    ...resetCreditExpiryDeadlines(
      observed.snapshot,
      prior,
      resetCreditsNextExpiresAt,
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
  const credits = metadataOnlyCredits(ctx);
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...prior,
    ...identityFields(observed.snapshot, prior, planType),
    ...reset,
    ...credits,
    ...resetCreditExpiryDeadlines(
      observed.snapshot,
      prior,
      credits.subscriptionResetCreditsNextExpiresAt,
    ),
    ...ctx.backoff,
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
  readonly backoff: ReturnType<typeof activeUsageBackoff>;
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
        ...args.backoff,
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
    backoff: args.backoff,
  };
  if (
    hasPercentage(obsFiveHour) ||
    hasPercentage(obsWeekly) ||
    obsModelWindows.some(hasPercentage)
  ) {
    return measuredQuotaUpdate(ctx);
  }
  // Non-quota metadata (e.g. Codex credits-only or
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
    accountEmail: account.hideAccountIdentity
      ? null
      : ((quotaFresh ? snapshot?.accountEmail : undefined) ??
        provider.accountEmail),
    workspaceName: account.hideAccountIdentity
      ? null
      : ((quotaFresh ? snapshot?.workspaceName : undefined) ??
        provider.workspaceName),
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
  const hasVisibleUsage = [fiveHour, weekly, ...modelWindows].some(
    hasPercentage,
  );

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
