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

const storedSubscriptionUsageCacheSchema = object({
  metadataObservedAtMs: number().optional(),
  profileObservedAtMs: number().optional(),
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
  resetCreditExpiryObservedAtMs: number().optional(),
  resetCreditCountValidFromMs: number().optional(),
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
  profile: ModelProviderSubscriptionUsageCache | undefined,
  prior: StoredSnapshot,
  planType: string | undefined,
) {
  return {
    accountEmail: profile?.accountEmail ?? prior?.accountEmail ?? null,
    workspaceName: profile?.workspaceName ?? prior?.workspaceName ?? null,
    planType: planType ?? prior?.planType ?? null,
    profileObservedAtMs: prior?.profileObservedAtMs,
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

// A deadline only applies to counts observed before it, in either arrival order.
function expiryForCount(
  expiry: string | null | undefined,
  countObservedAtMs: number,
) {
  return expiry && Date.parse(expiry) <= countObservedAtMs ? null : expiry;
}

function codexCredits(ctx: CacheUpdateContext) {
  const { observed, prior } = ctx;
  const validFrom = prior?.resetCreditCountValidFromMs;
  const stale = validFrom !== undefined && observed.startedAtMs < validFrom;
  const count = stale
    ? null
    : (observed.snapshot.subscriptionResetCredits ?? null);
  const expiry = prior?.subscriptionResetCreditsNextExpiresAt;
  // A zero balance ends the old entitlement. Don't discard details from a
  // newer observation that arrived ahead of this summary.
  const clearedByZero =
    count === 0 &&
    (prior?.resetCreditExpiryObservedAtMs ?? 0) <= observed.startedAtMs;
  return {
    subscriptionCredits: observed.snapshot.subscriptionCredits ?? null,
    subscriptionResetCredits: count,
    resetCreditCountValidFromMs: stale ? validFrom : undefined,
    subscriptionResetCreditsNextExpiresAt: clearedByZero
      ? null
      : expiryForCount(expiry, observed.startedAtMs),
    resetCreditExpiryObservedAtMs: clearedByZero
      ? observed.startedAtMs
      : prior?.resetCreditExpiryObservedAtMs,
  };
}

function liveResetCredits(snapshot: StoredSnapshot, nowMs: number) {
  const count = snapshot?.subscriptionResetCredits;
  const expiry = snapshot?.subscriptionResetCreditsNextExpiresAt;
  const deadline = expiry ? Date.parse(expiry) : undefined;
  const expired = deadline !== undefined && deadline <= nowMs;
  return {
    subscriptionResetCredits:
      count && expired ? undefined : (count ?? undefined),
    // New details replace the date. A summary captured before that date
    // can still be in flight, even if the quota itself is newer.
    resetCreditCountValidFromMs: expired
      ? deadline
      : snapshot?.resetCreditCountValidFromMs,
  };
}

function metadataOnlyFields(ctx: CacheUpdateContext) {
  const { account, observed, planType } = ctx;
  if (account.type === "antigravity" && planType !== undefined) {
    return { metadataObservedAtMs: observed.startedAtMs };
  }
  const { snapshot } = observed;
  if (snapshot.resetCreditExpiryObservedAtMs !== undefined) {
    const countObservedAtMs = Math.max(
      account.subscriptionUsageCachedAt?.getTime() ?? 0,
      ctx.prior?.metadataObservedAtMs ?? 0,
    );
    return {
      resetCreditExpiryObservedAtMs: snapshot.resetCreditExpiryObservedAtMs,
      subscriptionResetCreditsNextExpiresAt: expiryForCount(
        snapshot.subscriptionResetCreditsNextExpiresAt,
        countObservedAtMs,
      ),
      ...liveResetCredits(ctx.prior, ctx.nowMs),
    };
  }
  if (account.type !== "codex-oauth-token") {
    return {};
  }
  if (
    isPresent(snapshot.subscriptionCredits) ||
    isPresent(snapshot.subscriptionResetCredits)
  ) {
    return { ...codexCredits(ctx), metadataObservedAtMs: observed.startedAtMs };
  }
  // A profile-only report must not advance the quota or credit timestamp.
  if (planType !== undefined || ctx.profile?.workspaceName) {
    return { profileObservedAtMs: observed.startedAtMs };
  }
  return observed.usage ? {} : null;
}

interface CacheUpdateContext {
  readonly account: AccountRow;
  readonly prior: StoredSnapshot;
  readonly observed: ObservedSubscription;
  readonly obsFiveHour: UsageWindow | null;
  readonly obsWeekly: UsageWindow | null;
  readonly obsModelWindows: readonly ModelUsageWindow[];
  readonly planType: string | undefined;
  readonly profile: ModelProviderSubscriptionUsageCache | undefined;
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
  const antigravityMetadataObservedAtMs =
    account.type === "antigravity"
      ? planType !== undefined
        ? Math.max(prior?.metadataObservedAtMs ?? 0, observed.startedAtMs)
        : prior?.metadataObservedAtMs
      : undefined;
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...identityFields(ctx.profile, prior, planType),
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
    ...(account.type === "codex-oauth-token" ? codexCredits(ctx) : {}),
  };
  return {
    planType,
    ...persistedResetColumns(reset),
    subscriptionUsageCache,
    subscriptionUsageCachedAt: new Date(observed.startedAtMs),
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
  const metadata = metadataOnlyFields(ctx);
  if (metadata === null) {
    return null;
  }
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...prior,
    ...identityFields(ctx.profile, prior, planType),
    ...reset,
    ...metadata,
    ...ctx.backoff,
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
  readonly observed?: ObservedSubscription;
  readonly nowMs: number;
  readonly backoff: ReturnType<typeof activeUsageBackoff>;
}) {
  const { account, observed, nowMs } = args;
  const { snapshot: prior } = storedSubscription(account);

  if (!observed) {
    return {
      subscriptionUsageCache: {
        ...prior,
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
  // A late summary can still supply a missing measurement.
  const profile =
    prior?.profileObservedAtMs !== undefined &&
    observed.startedAtMs <= prior.profileObservedAtMs
      ? undefined
      : observed.snapshot;
  const ctx: CacheUpdateContext = {
    account,
    prior,
    observed,
    obsFiveHour,
    obsWeekly,
    obsModelWindows,
    profile,
    planType: boundedText(profile?.planType, PLAN_TYPE_MAX_LENGTH),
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

function visibleCredits(
  accountType: string,
  snapshot: StoredSnapshot,
  nowMs: number,
) {
  const { subscriptionResetCredits: count } = liveResetCredits(snapshot, nowMs);
  const expiry = snapshot?.subscriptionResetCreditsNextExpiresAt;
  return {
    subscriptionCredits: subscriptionCreditsField(
      accountType,
      snapshot?.subscriptionCredits,
    ),
    subscriptionResetCredits: count,
    subscriptionResetCreditsNextExpiresAt: count && expiry ? expiry : null,
  };
}

function responseProfileFields(
  account: AccountRow,
  provider: ModelProviderResponse,
  snapshot: StoredSnapshot,
) {
  return {
    accountEmail: account.hideAccountIdentity
      ? null
      : (snapshot?.accountEmail ?? provider.accountEmail),
    workspaceName: account.hideAccountIdentity
      ? null
      : (snapshot?.workspaceName ?? provider.workspaceName),
    planType: account.planType ?? snapshot?.planType ?? null,
  };
}

export function subscriptionResponse(
  stored: StoredSubscription,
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

  const fiveHour = liveWindow(snapshot?.subscriptionUsage?.fiveHour, nowMs);
  const weekly = liveWindow(snapshot?.subscriptionUsage?.weekly, nowMs);
  const modelWindows = (snapshot?.subscriptionUsage?.modelWindows ?? [])
    .map((window) => {
      return liveWindow(window, nowMs);
    })
    .filter((window): window is ModelUsageWindow => {
      return window !== null;
    });
  const hasVisibleUsage = [fiveHour, weekly, ...modelWindows].some(
    hasPercentage,
  );

  return {
    ...provider,
    ...responseProfileFields(account, provider, snapshot),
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
    ...visibleCredits(account.type, snapshot, nowMs),
  };
}
