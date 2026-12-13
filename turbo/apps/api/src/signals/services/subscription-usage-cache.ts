import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageWindowSchema,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import type { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { number, object, string } from "zod";

import { accountResponse } from "./model-provider-account.service";
import {
  codexResetWindow,
  codexWindowPeriod,
  fixedWindowReset,
} from "./subscription-usage-windows";

type AccountRow = typeof modelProviderAccounts.$inferSelect;
const PLAN_TYPE_MAX_LENGTH = 32;
const SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH = 64;
const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;

const cachedWindowSchema = modelProviderSubscriptionUsageWindowSchema.extend({
  priorAmount: modelProviderSubscriptionUsageWindowSchema
    .omit({ windowSeconds: true })
    .extend({ observedAtMs: number(), cachedAtMs: number() })
    .optional(),
});

const storedSubscriptionUsageCacheSchema = object({
  observedAtMs: number().optional(),
  separateBalance: object({
    value: modelProviderSubscriptionCreditsSchema,
    observedAtMs: number(),
  }).optional(),
  separateResetCount: object({
    value: number().int().nonnegative(),
    observedAtMs: number(),
  }).optional(),
  resetCreditExpiryTrustedUntilMs: number().optional(),
  accountEmail: string().nullable().optional(),
  workspaceName: string().nullable().optional(),
  planType: string().nullable().optional(),
  subscriptionResetPeriod: string().nullable().optional(),
  subscriptionNextResetAt: string().nullable().optional(),
  subscriptionUsage: object({
    fiveHour: cachedWindowSchema.nullable(),
    weekly: cachedWindowSchema.nullable(),
  })
    .nullable()
    .optional(),
  subscriptionCredits: modelProviderSubscriptionCreditsSchema
    .nullable()
    .optional(),
  subscriptionResetCredits: number().int().nonnegative().nullable().optional(),
  subscriptionResetCreditsNextExpiresAt: string().nullable().optional(),
});

type UsageWindow = NonNullable<
  NonNullable<ModelProviderResponse["subscriptionUsage"]>["fiveHour"]
>;
type CachedWindow = NonNullable<
  NonNullable<
    ModelProviderSubscriptionUsageCache["subscriptionUsage"]
  >["fiveHour"]
>;
type Amount = NonNullable<CachedWindow["priorAmount"]>;

function hasPercentage(window: UsageWindow) {
  return window.remainingPercent !== null || window.usedPercent !== null;
}

function fresh(observedAtMs: number | undefined, nowMs: number) {
  return (
    observedAtMs !== undefined &&
    nowMs - observedAtMs < SUBSCRIPTION_USAGE_CACHE_TTL_MS
  );
}

// Clients can reconstruct a window from this pair when quota is unavailable.
function subscriptionResetFields(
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

// Keep the raw row for conditional writes. Only validated quota fields enter
// a response or carry over to another observation.
export function storedSubscription(account: AccountRow) {
  const snapshot = account.subscriptionUsageCache
    ? storedSubscriptionUsageCacheSchema.safeParse(
        account.subscriptionUsageCache,
      ).data
    : undefined;
  const cachedAtMs = account.subscriptionUsageCachedAt?.getTime();
  return {
    account,
    snapshot,
    cachedAtMs,
    observedAtMs: snapshot?.observedAtMs ?? cachedAtMs,
  };
}

type StoredSubscription = ReturnType<typeof storedSubscription>;

function amountDeadline(amount: Amount) {
  const ttl = amount.observedAtMs + SUBSCRIPTION_USAGE_CACHE_TTL_MS;
  if (!amount.resetAt) {
    return ttl;
  }
  const reset = Date.parse(amount.resetAt);
  return amount.remainingPercent === 0 ? reset : Math.min(reset, ttl);
}

// A window has one duration and a latest reset. Its percentage can expire
// earlier. Use this same view for admission, refresh and the final response.
function windowAt(
  { snapshot, observedAtMs, cachedAtMs }: StoredSubscription,
  period: "fiveHour" | "weekly",
  nowMs: number,
) {
  const value = snapshot?.subscriptionUsage?.[period];
  const resetAt =
    value?.resetAt && Date.parse(value.resetAt) > nowMs ? value.resetAt : null;
  let amount = value?.priorAmount;
  if (
    value &&
    hasPercentage(value) &&
    cachedAtMs !== undefined &&
    observedAtMs !== undefined
  ) {
    amount = {
      usedPercent: value.usedPercent,
      remainingPercent: value.remainingPercent,
      resetAt: value.resetAt,
      observedAtMs,
      cachedAtMs,
    };
  }
  const active = amount && amountDeadline(amount) > nowMs ? amount : undefined;
  return {
    windowSeconds: value && (active || resetAt) ? value.windowSeconds : null,
    resetAt,
    amount: active,
    expired: Boolean(value && (amount ? !active : !resetAt)),
  };
}

type WindowState = ReturnType<typeof windowAt>;

function freshQuota(stored: StoredSubscription, nowMs: number) {
  if (
    stored.account.subscriptionUsageCache?.lastRead?.outcome === "miss" ||
    stored.cachedAtMs === undefined ||
    !fresh(stored.observedAtMs, nowMs)
  ) {
    return false;
  }
  const fiveHour = windowAt(stored, "fiveHour", nowMs);
  const weekly = windowAt(stored, "weekly", nowMs);
  return (
    !fiveHour.expired &&
    !weekly.expired &&
    (fiveHour.amount?.cachedAtMs === stored.cachedAtMs ||
      weekly.amount?.cachedAtMs === stored.cachedAtMs)
  );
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
    (account.subscriptionUsageCache?.antigravityQuotaRetryAfterMs ?? 0) > nowMs
  ) {
    return false;
  }
  return !freshQuota(stored, nowMs);
}

interface ObservedSubscription {
  readonly snapshot: ModelProviderSubscriptionUsageCache;
  readonly startedAtMs: number;
  readonly forceRefresh: boolean;
}

function usageWindow(
  windowSeconds: number | null,
  resetAt: string | null,
  amount?: Pick<UsageWindow, "usedPercent" | "remainingPercent">,
): UsageWindow {
  return {
    windowSeconds,
    resetAt,
    usedPercent: amount?.usedPercent ?? null,
    remainingPercent: amount?.remainingPercent ?? null,
  };
}

// Resolve identity before reusing either a percentage or a reset. A late
// report about a previous cycle cannot invalidate a newer measurement.
function matchWindow(previous: WindowState, incoming: UsageWindow | null) {
  if (
    previous.windowSeconds !== null &&
    incoming !== null &&
    incoming.windowSeconds !== null &&
    previous.windowSeconds !== incoming.windowSeconds
  ) {
    return {
      update: incoming,
      windowSeconds: incoming.windowSeconds,
      resetAt: incoming.resetAt,
      amount: undefined,
      replacedResetAt: previous.resetAt,
    };
  }
  const { amount } = previous;
  const update =
    incoming?.resetAt &&
    amount &&
    Date.parse(incoming.resetAt) < amount.observedAtMs
      ? null
      : incoming;
  return {
    update,
    windowSeconds: update?.windowSeconds ?? previous.windowSeconds,
    resetAt: update?.resetAt ?? previous.resetAt,
    amount,
    replacedResetAt: null,
  };
}

function observeWindow(
  previous: WindowState,
  incoming: UsageWindow | null,
  startedAtMs: number,
) {
  const { update, windowSeconds, resetAt, amount, replacedResetAt } =
    matchWindow(previous, incoming);
  const elapsed = resetAt !== null && Date.parse(resetAt) <= startedAtMs;
  // A reset alone can shorten a measurement's life, never extend it.
  const priorAmount =
    amount &&
    update?.resetAt &&
    Date.parse(update.resetAt) <= amountDeadline(amount)
      ? { ...amount, resetAt: update.resetAt }
      : amount;
  return {
    windowSeconds,
    resetAt,
    elapsed,
    measured:
      update && !elapsed && hasPercentage(update)
        ? usageWindow(windowSeconds, resetAt, update)
        : null,
    priorAmount,
    reported: update?.resetAt
      ? { windowSeconds, resetAt: update.resetAt }
      : null,
    replacedResetAt,
  };
}

type ObservedWindow = ReturnType<typeof observeWindow>;

function storeWindow(
  window: ObservedWindow,
  refreshed: boolean,
  previousCachedAtMs: number | undefined,
): CachedWindow | null {
  if (window.measured) {
    return window.measured;
  }
  if (refreshed && window.elapsed) {
    return null;
  }
  const { windowSeconds, resetAt, priorAmount } = window;
  // A partial success replaces the quota snapshot. Only a still-exhausted
  // sibling can carry forward. A failed refresh leaves ordinary hits intact.
  const amount =
    !refreshed || priorAmount?.remainingPercent === 0 ? priorAmount : undefined;
  if (!amount && !resetAt) {
    return null;
  }
  if (
    !refreshed &&
    amount &&
    amount.cachedAtMs === previousCachedAtMs &&
    amount.resetAt === resetAt
  ) {
    return usageWindow(windowSeconds, resetAt, amount);
  }
  return { ...usageWindow(windowSeconds, resetAt), priorAmount: amount };
}

function observedResetSummary(
  account: AccountRow,
  short: ObservedWindow,
  long: ObservedWindow,
) {
  // Only newly reported deadlines can change the summary. If its window
  // was replaced, a surviving window may still own the same deadline.
  const next = account.subscriptionNextResetAt?.toISOString();
  const replacing =
    next && (short.replacedResetAt === next || long.replacedResetAt === next);
  if (!short.reported && !long.reported && !replacing) {
    return undefined;
  }
  function candidate(window: ObservedWindow) {
    if (short.reported || long.reported) {
      return window.reported;
    }
    return window.resetAt === next ? window : null;
  }
  const primary = candidate(short);
  const secondary = candidate(long);
  if (account.type === "codex-oauth-token") {
    const reset = codexResetWindow(primary, secondary);
    return {
      subscriptionResetPeriod: codexWindowPeriod(reset?.windowSeconds),
      subscriptionNextResetAt: reset?.resetAt ?? null,
    };
  }
  return (
    fixedWindowReset(primary?.resetAt, secondary?.resetAt) ?? {
      subscriptionResetPeriod: null,
      subscriptionNextResetAt: null,
    }
  );
}

function mergeUsage(
  stored: StoredSubscription,
  observation?: ObservedSubscription,
) {
  const usage = observation?.snapshot.subscriptionUsage;
  if (!observation || !usage) {
    return {
      subscriptionUsage: stored.snapshot?.subscriptionUsage,
      refreshed: undefined,
      summary: undefined,
    };
  }
  // Keep windows valid at admission. A reset during I/O must still make
  // the next request due even though it is omitted from this response.
  const { startedAtMs } = observation;
  const short = observeWindow(
    windowAt(stored, "fiveHour", startedAtMs),
    usage.fiveHour,
    startedAtMs,
  );
  const long = observeWindow(
    windowAt(stored, "weekly", startedAtMs),
    usage.weekly,
    startedAtMs,
  );
  const measured = Boolean(short.measured || long.measured);
  return {
    refreshed: measured ? observation : undefined,
    summary: observedResetSummary(stored.account, short, long),
    subscriptionUsage: {
      fiveHour: storeWindow(short, measured, stored.cachedAtMs),
      weekly: storeWindow(long, measured, stored.cachedAtMs),
    },
  };
}

function creditReading<T>(
  value: T | null | undefined,
  observedAtMs: number | undefined,
  separate: { readonly value: T; readonly observedAtMs: number } | undefined,
  nowMs: number,
) {
  if (separate) {
    return fresh(separate.observedAtMs, nowMs) ? separate : undefined;
  }
  return value !== null &&
    value !== undefined &&
    observedAtMs !== undefined &&
    fresh(observedAtMs, nowMs)
    ? { value, observedAtMs }
    : undefined;
}

function creditReadings(
  snapshot: ModelProviderSubscriptionUsageCache | undefined,
  observedAtMs: number | undefined,
  nowMs: number,
) {
  const balance = creditReading(
    snapshot?.subscriptionCredits,
    observedAtMs,
    snapshot?.separateBalance,
    nowMs,
  );
  const count = creditReading(
    snapshot?.subscriptionResetCredits,
    observedAtMs,
    snapshot?.separateResetCount,
    nowMs,
  );
  const expiry = snapshot?.subscriptionResetCreditsNextExpiresAt;
  const deadline =
    snapshot?.resetCreditExpiryTrustedUntilMs ??
    (observedAtMs !== undefined
      ? observedAtMs + SUBSCRIPTION_USAGE_CACHE_TTL_MS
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
  providerType: string,
  balance?: CreditReadings["balance"],
) {
  return providerType === "codex-oauth-token"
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
  providerType: string,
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
      providerType,
      balance?.observedAtMs === quotaAtMs ? balance : undefined,
    ),
    separateBalance: balance?.observedAtMs !== quotaAtMs ? balance : undefined,
    subscriptionResetCredits:
      count?.observedAtMs === quotaAtMs ? count?.value : undefined,
    separateResetCount: count?.observedAtMs !== quotaAtMs ? count : undefined,
    subscriptionResetCreditsNextExpiresAt: detail?.expiry ?? null,
    resetCreditExpiryTrustedUntilMs: detail?.deadline,
  };
}

function boundedText(
  value: string | null | undefined,
  maxLength: number,
): string | undefined {
  const trimmed = value?.trim();
  return trimmed && trimmed.length <= maxLength ? trimmed : undefined;
}

function persistedResetColumns(
  reset: ReturnType<typeof subscriptionResetFields> | undefined,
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

// The public timestamp orders forced refreshes even on a lagging worker.
// It is assigned only on publication and never sets a reading's lifetime.
function publishedAt(prior: Date | null, refreshed?: ObservedSubscription) {
  if (!refreshed) {
    return prior;
  }
  const { forceRefresh, startedAtMs } = refreshed;
  return new Date(
    forceRefresh && prior
      ? Math.max(startedAtMs, prior.getTime() + 1)
      : startedAtMs,
  );
}

// Only a completed provider attempt writes the cache. A partial response
// may establish a new tier or credit count without advancing the quota age.
export function subscriptionCacheUpdate(args: {
  readonly account: AccountRow;
  readonly readId: string;
  readonly observed?: ObservedSubscription;
  readonly nowMs: number;
  readonly retryAfterMs?: number;
}) {
  const { account, observed, nowMs } = args;
  const stored = storedSubscription(account);
  const { subscriptionUsage, refreshed, summary } = mergeUsage(
    stored,
    observed,
  );
  const reset = summary && subscriptionResetFields(summary, nowMs);
  const prior = stored.snapshot;
  const cachedAt = publishedAt(account.subscriptionUsageCachedAt, refreshed);
  const observedAtMs = refreshed?.startedAtMs ?? stored.observedAtMs;
  const credits =
    observed &&
    mergeCredits(
      account.type,
      creditReadings(observed.snapshot, observed.startedAtMs, nowMs),
      creditReadings(prior, stored.observedAtMs, nowMs),
      observedAtMs,
    );
  const snapshot = refreshed?.snapshot ?? {
    ...prior,
    antigravityQuotaRetryAfterMs:
      args.retryAfterMs ??
      account.subscriptionUsageCache?.antigravityQuotaRetryAfterMs,
    planType: observed?.snapshot.planType ?? prior?.planType,
  };
  const subscriptionUsageCache: ModelProviderSubscriptionUsageCache = {
    ...snapshot,
    ...reset,
    ...credits,
    subscriptionUsage,
    observedAtMs:
      observedAtMs !== cachedAt?.getTime() ? observedAtMs : undefined,
    // A failed read may preserve a warm quota, but cannot make an expired
    // snapshot fresh by removing the window that made it due.
    lastRead: {
      id: args.readId,
      outcome: refreshed
        ? "refreshed"
        : freshQuota(stored, nowMs)
          ? "preserved"
          : "miss",
    },
  };
  return {
    planType: boundedText(observed?.snapshot.planType, PLAN_TYPE_MAX_LENGTH),
    ...persistedResetColumns(reset),
    subscriptionUsageCache,
    subscriptionUsageCachedAt: cachedAt,
  };
}

function quotaFields(
  stored: StoredSubscription,
  allowUsage: boolean,
  nowMs: number,
) {
  function visible({ windowSeconds, resetAt, amount }: WindowState) {
    if (amount && (allowUsage || amount.remainingPercent === 0)) {
      return {
        value: usageWindow(windowSeconds, amount.resetAt, amount),
        cachedAtMs: amount.cachedAtMs,
      };
    }
    return {
      value: allowUsage && resetAt ? usageWindow(windowSeconds, resetAt) : null,
      cachedAtMs: undefined,
    };
  }
  const fiveHour = visible(windowAt(stored, "fiveHour", nowMs));
  const weekly = visible(windowAt(stored, "weekly", nowMs));
  const latest =
    fiveHour.cachedAtMs !== undefined && weekly.cachedAtMs !== undefined
      ? Math.max(fiveHour.cachedAtMs, weekly.cachedAtMs)
      : (fiveHour.cachedAtMs ?? weekly.cachedAtMs);
  return {
    subscriptionUsage:
      latest !== undefined
        ? { fiveHour: fiveHour.value, weekly: weekly.value }
        : null,
    subscriptionUsageCachedAt:
      latest !== undefined ? new Date(latest).toISOString() : null,
  };
}

// One account can cross its reset or TTL while another is loading. Project
// the whole list at the same instant, without retrying any provider reads.
export function subscriptionResponse(
  stored: StoredSubscription,
  allowUsage: boolean,
  nowMs: number,
): ModelProviderResponse {
  const { account, snapshot, observedAtMs } = stored;
  const provider = accountResponse(account);
  if (account.needsReconnect) {
    return {
      ...provider,
      ...subscriptionResetFields(provider, nowMs),
      subscriptionCredits: subscriptionCredits(account.type),
      subscriptionUsageCachedAt: null,
    };
  }
  const credits = creditReadings(snapshot, observedAtMs, nowMs);
  const usage = allowUsage && fresh(observedAtMs, nowMs) ? snapshot : undefined;
  return {
    ...provider,
    accountEmail: usage?.accountEmail ?? provider.accountEmail,
    workspaceName: usage?.workspaceName ?? provider.workspaceName,
    planType: account.planType ?? usage?.planType ?? null,
    // A reset-only response updates the account without renewing the quota.
    ...subscriptionResetFields(provider, nowMs),
    ...quotaFields(stored, usage !== undefined, nowMs),
    subscriptionCredits: subscriptionCredits(account.type, credits.balance),
    subscriptionResetCredits: credits.count?.value,
    subscriptionResetCreditsNextExpiresAt: credits.detail?.expiry ?? null,
  };
}
