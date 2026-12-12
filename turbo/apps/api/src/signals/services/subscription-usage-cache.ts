import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageSchema,
  modelProviderSubscriptionUsageWindowSchema,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import type { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { number, object, string, enum as zEnum } from "zod";

import { codexResetWindow, codexWindowPeriod } from "./codex-usage.service";
import { accountResponse } from "./model-provider-account.service";

type AccountRow = typeof modelProviderAccounts.$inferSelect;
const PLAN_TYPE_MAX_LENGTH = 32;
const SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH = 64;
const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;

const storedSubscriptionUsageCacheSchema = object({
  laterResets: modelProviderSubscriptionUsageSchema.optional(),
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

function hasPercentage(window: UsageWindow) {
  return (
    window !== null &&
    (window.remainingPercent !== null || window.usedPercent !== null)
  );
}

// A provider can report a reset without reporting the percentage. That
// deadline still limits the cache lifetime when the other window has quota.
function currentWindow(window: UsageWindow | undefined, nowMs: number) {
  if (!window) {
    return null;
  }
  if (window.resetAt) {
    return Date.parse(window.resetAt) > nowMs ? window : null;
  }
  return hasPercentage(window) ? window : null;
}

function fresh(cachedAtMs: number | undefined, nowMs: number) {
  return (
    cachedAtMs !== undefined &&
    nowMs - cachedAtMs < SUBSCRIPTION_USAGE_CACHE_TTL_MS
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
  return {
    account,
    snapshot,
    cachedAtMs: account.subscriptionUsageCachedAt?.getTime(),
  };
}

type StoredSubscription = ReturnType<typeof storedSubscription>;

// Before starting a read, any elapsed window makes the account due again.
export function subscriptionUsageDue(
  { account, snapshot, cachedAtMs }: StoredSubscription,
  nowMs: number,
  forceRefresh: boolean,
): boolean {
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
  const usage = snapshot?.subscriptionUsage;
  const retained = snapshot?.retainedExhaustion;
  return (
    !fresh(cachedAtMs, nowMs) ||
    !usage ||
    (!hasPercentage(usage.fiveHour) && !hasPercentage(usage.weekly)) ||
    (usage.fiveHour !== null && !currentWindow(usage.fiveHour, nowMs)) ||
    (usage.weekly !== null && !currentWindow(usage.weekly, nowMs)) ||
    (retained !== undefined && !activeExhaustion(retained, nowMs))
  );
}

type QuotaReading = NonNullable<
  ModelProviderSubscriptionUsageCache["retainedExhaustion"]
>;

function quotaDeadline(value: NonNullable<UsageWindow>, cachedAtMs: number) {
  return value.resetAt
    ? Date.parse(value.resetAt)
    : cachedAtMs + SUBSCRIPTION_USAGE_CACHE_TTL_MS;
}

function activeExhaustion(reading: QuotaReading, nowMs: number) {
  const { value, cachedAtMs } = reading;
  return (
    value.remainingPercent === 0 && quotaDeadline(value, cachedAtMs) > nowMs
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
  if (retained?.period === period && activeExhaustion(retained, nowMs)) {
    return retained;
  }
  const value = snapshot?.subscriptionUsage?.[period];
  if (!value || cachedAtMs === undefined) {
    return undefined;
  }
  const reading = { period, value, cachedAtMs };
  if (hasUsage && fresh(cachedAtMs, nowMs) && currentWindow(value, nowMs)) {
    return reading;
  }
  return activeExhaustion(reading, nowMs) ? reading : undefined;
}

interface ObservedSubscription {
  readonly snapshot: ModelProviderSubscriptionUsageCache;
  readonly startedAtMs: number;
  // A forced refresh can advance this timestamp beyond the actual start.
  readonly cachedAt: Date;
}

// An already elapsed measurement cannot supply a percentage. Its deadline
// still retires an older reading that did not include a reset.
function resetOnly(window: UsageWindow) {
  return window?.resetAt
    ? { ...window, usedPercent: null, remainingPercent: null }
    : null;
}

// Codex can report different durations in the same primary/secondary slot.
function durationChanged(
  previous: NonNullable<UsageWindow>,
  next: UsageWindow,
) {
  return (
    previous.windowSeconds !== null &&
    next !== null &&
    next.windowSeconds !== null &&
    previous.windowSeconds !== next.windowSeconds
  );
}

// Keep the duration of a live reading or pending reset across partial
// observations. A missing percentage stays unknown here.
function resolveWindow(
  { snapshot, account, cachedAtMs }: StoredSubscription,
  period: QuotaReading["period"],
  incoming: UsageWindow,
  startedAtMs: number,
) {
  const pending = currentWindow(
    snapshot?.laterResets?.[period] ?? snapshot?.subscriptionUsage?.[period],
    startedAtMs,
  );
  const previous = pending?.resetAt
    ? pending
    : quotaReading(snapshot, period, cachedAtMs, startedAtMs, true)?.value;
  if (!previous || (!incoming && !previous.resetAt)) {
    return { window: incoming, replacesReset: false };
  }
  if (durationChanged(previous, incoming)) {
    // Different windows can share a deadline. Only retire the summary
    // when it belongs to the window being replaced.
    return {
      window: incoming,
      replacesReset:
        previous.resetAt === account.subscriptionNextResetAt?.toISOString() &&
        (account.type !== "codex-oauth-token" ||
          !account.subscriptionResetPeriod ||
          account.subscriptionResetPeriod ===
            codexWindowPeriod(previous.windowSeconds)),
    };
  }
  return {
    window: incoming
      ? {
          ...incoming,
          windowSeconds: incoming.windowSeconds ?? previous.windowSeconds,
          resetAt: incoming.resetAt ?? previous.resetAt,
        }
      : { ...previous, usedPercent: null, remainingPercent: null },
    replacesReset: false,
  };
}

// A reset without a percentage can shorten a previous reading, never
// extend it. Keep deadlines even for windows that had no reading yet.
function applyResetDeadlines(
  { snapshot, cachedAtMs }: StoredSubscription,
  updates: NonNullable<
    ModelProviderSubscriptionUsageCache["subscriptionUsage"]
  >,
) {
  const prior = snapshot?.subscriptionUsage;
  if (!updates.fiveHour && !updates.weekly) {
    return snapshot;
  }

  function updateWindow(
    period: QuotaReading["period"],
    value: UsageWindow | undefined,
    observedAtMs: number | undefined,
  ) {
    const update = updates[period];
    const unchanged = {
      value: value ?? null,
      later: snapshot?.laterResets?.[period] ?? null,
    };
    if (!update?.resetAt) {
      return unchanged;
    }
    // A deadline can arrive before the first measurement of this window.
    if (
      !value ||
      observedAtMs === undefined ||
      !hasPercentage(value) ||
      durationChanged(value, update)
    ) {
      return { value: update, later: null };
    }
    const reset = Date.parse(update.resetAt);
    if (reset < observedAtMs) {
      return unchanged;
    }
    // The old amount still expires on time. A new measurement without a
    // reset can use the later deadline even after the old amount expires.
    if (reset > quotaDeadline(value, observedAtMs)) {
      return { value, later: update };
    }
    return {
      value: {
        ...value,
        resetAt: update.resetAt,
        windowSeconds: update.windowSeconds ?? value.windowSeconds,
      },
      later: null,
    };
  }

  const fiveHour = updateWindow("fiveHour", prior?.fiveHour, cachedAtMs);
  const weekly = updateWindow("weekly", prior?.weekly, cachedAtMs);
  const retained = snapshot?.retainedExhaustion;
  const exhaustion =
    retained &&
    updateWindow(retained.period, retained.value, retained.cachedAtMs).value;
  return {
    ...snapshot,
    subscriptionUsage: { fiveHour: fiveHour.value, weekly: weekly.value },
    laterResets:
      fiveHour.later || weekly.later
        ? { fiveHour: fiveHour.later, weekly: weekly.later }
        : undefined,
    retainedExhaustion:
      retained && exhaustion?.remainingPercent === 0
        ? { ...retained, value: exhaustion }
        : undefined,
  };
}

function observedResetSummary(
  providerType: string,
  snapshot: ModelProviderSubscriptionUsageCache,
  short: ReturnType<typeof resolveWindow>,
  long: ReturnType<typeof resolveWindow>,
) {
  // Only a reported deadline can replace the summary. Its duration belongs
  // to the resolved window, even if this response omitted the duration.
  if (providerType === "codex-oauth-token") {
    const usage = snapshot.subscriptionUsage;
    const reset = codexResetWindow(
      usage?.fiveHour?.resetAt ? short.window : null,
      usage?.weekly?.resetAt ? long.window : null,
    );
    if (reset) {
      return {
        subscriptionResetPeriod: codexWindowPeriod(reset.windowSeconds),
        subscriptionNextResetAt: reset.resetAt,
      };
    }
  } else if (snapshot.subscriptionNextResetAt) {
    return {
      subscriptionResetPeriod: snapshot.subscriptionResetPeriod,
      subscriptionNextResetAt: snapshot.subscriptionNextResetAt,
    };
  }
  return short.replacesReset || long.replacesReset
    ? { subscriptionResetPeriod: null, subscriptionNextResetAt: null }
    : undefined;
}

function mergeUsage(
  stored: StoredSubscription,
  observation?: ObservedSubscription,
) {
  // Keep windows valid when the read started. If one resets during the read,
  // the response omits it and the next request still sees that it is due.
  const usage = observation?.snapshot.subscriptionUsage;
  if (!observation || !usage) {
    return { prior: stored.snapshot, reading: null, summary: undefined };
  }
  const { startedAtMs } = observation;
  const short = resolveWindow(stored, "fiveHour", usage.fiveHour, startedAtMs);
  const long = resolveWindow(stored, "weekly", usage.weekly, startedAtMs);
  const summary = observedResetSummary(
    stored.account.type,
    observation.snapshot,
    short,
    long,
  );
  const fiveHour = currentWindow(short.window, startedAtMs);
  const weekly = currentWindow(long.window, startedAtMs);
  const hasFiveHour = hasPercentage(fiveHour);
  const hasWeekly = hasPercentage(weekly);
  const prior = applyResetDeadlines(stored, {
    fiveHour: usage.fiveHour && !hasFiveHour ? resetOnly(short.window) : null,
    weekly: usage.weekly && !hasWeekly ? resetOnly(long.window) : null,
  });
  if (!hasFiveHour && !hasWeekly) {
    return { prior, reading: null, summary };
  }
  const missing = !hasFiveHour ? "fiveHour" : !hasWeekly ? "weekly" : undefined;
  return {
    prior,
    summary,
    reading: {
      subscriptionUsage: { fiveHour, weekly },
      retainedExhaustion:
        missing &&
        quotaReading(prior, missing, stored.cachedAtMs, startedAtMs, false),
    },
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
  const { prior, reading: usage, summary } = mergeUsage(stored, observed);
  const reset = summary && subscriptionResetFields(summary, nowMs);
  const previousMs = stored.cachedAtMs;
  const cachedAt =
    usage && observed ? observed.cachedAt : account.subscriptionUsageCachedAt;
  const credits =
    observed &&
    mergeCredits(
      account.type,
      creditReadings(observed.snapshot, observed.cachedAt.getTime(), nowMs),
      creditReadings(prior, previousMs, nowMs),
      cachedAt?.getTime(),
    );
  const snapshot =
    usage && observed
      ? { ...observed.snapshot, ...usage }
      : {
          ...prior,
          antigravityQuotaRetryAfterMs:
            args.retryAfterMs ??
            account.subscriptionUsageCache?.antigravityQuotaRetryAfterMs,
          planType: observed?.snapshot.planType ?? prior?.planType,
        };
  return {
    planType: boundedText(observed?.snapshot.planType, PLAN_TYPE_MAX_LENGTH),
    ...persistedResetColumns(reset),
    subscriptionUsageCache: {
      ...snapshot,
      ...reset,
      ...credits,
      lastRead: { id: args.readId, hasUsage: Boolean(usage) },
    },
    subscriptionUsageCachedAt: cachedAt,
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
  { account, cachedAtMs, snapshot }: StoredSubscription,
  allowUsage: boolean,
  nowMs: number,
): ModelProviderResponse {
  const provider = accountResponse(account);
  if (account.needsReconnect) {
    return {
      ...provider,
      ...subscriptionResetFields(provider, nowMs),
      subscriptionCredits: subscriptionCredits(account.type),
      subscriptionUsageCachedAt: null,
    };
  }
  const credits = creditReadings(snapshot, cachedAtMs, nowMs);
  const usage = allowUsage && fresh(cachedAtMs, nowMs) ? snapshot : undefined;
  return {
    ...provider,
    accountEmail: usage?.accountEmail ?? provider.accountEmail,
    workspaceName: usage?.workspaceName ?? provider.workspaceName,
    planType: account.planType ?? usage?.planType ?? null,
    // A reset-only response updates the account without renewing the quota.
    ...subscriptionResetFields(provider, nowMs),
    ...quotaFields(
      quotaReading(snapshot, "fiveHour", cachedAtMs, nowMs, allowUsage),
      quotaReading(snapshot, "weekly", cachedAtMs, nowMs, allowUsage),
    ),
    subscriptionCredits: subscriptionCredits(account.type, credits.balance),
    subscriptionResetCredits: credits.count?.value,
    subscriptionResetCreditsNextExpiresAt: credits.detail?.expiry ?? null,
  };
}
