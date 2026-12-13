import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageWindowSchema,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import type { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { literal, number, object, string } from "zod";

import { accountResponse } from "./model-provider-account.service";
import type {
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  codexResetWindow,
  codexWindowPeriod,
  FIVE_HOUR_SECONDS,
  fixedWindowReset,
  selectUsageWindow,
  WEEK_SECONDS,
} from "./subscription-usage-windows";

type AccountRow = typeof modelProviderAccounts.$inferSelect;
const PLAN_TYPE_MAX_LENGTH = 32;
const SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH = 64;
const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;

const cachedWindowSchema = modelProviderSubscriptionUsageWindowSchema.extend({
  reportedAtMs: number().optional(),
  measuredAfterMs: number().optional(),
  priorAmount: modelProviderSubscriptionUsageWindowSchema
    .omit({ windowSeconds: true })
    .extend({
      carried: literal(true).optional(),
      observedAtMs: number(),
      cachedAtMs: number(),
    })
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

function hasPercentage(
  window: Pick<UsageWindow, "remainingPercent" | "usedPercent">,
) {
  return window.remainingPercent !== null || window.usedPercent !== null;
}

function fresh(observedAtMs: number | undefined, nowMs: number) {
  return (
    observedAtMs !== undefined &&
    nowMs - observedAtMs < SUBSCRIPTION_USAGE_CACHE_TTL_MS
  );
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

// A complete reading shares the snapshot's timestamps. Partial updates
// can date the percentage and window metadata independently.
function storedWindow(
  { snapshot, observedAtMs, cachedAtMs }: StoredSubscription,
  period: "fiveHour" | "weekly",
) {
  const value = snapshot?.subscriptionUsage?.[period];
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
  return {
    value,
    amount,
    observedAtMs: amount?.observedAtMs ?? observedAtMs,
  };
}

// Use the same live window for admission, refresh and the final response.
function windowAt(
  stored: StoredSubscription,
  period: "fiveHour" | "weekly",
  nowMs: number,
) {
  const { value, amount, observedAtMs } = storedWindow(stored, period);
  const resetAt =
    value?.resetAt && Date.parse(value.resetAt) > nowMs ? value.resetAt : null;
  const active = amount && amountDeadline(amount) > nowMs ? amount : undefined;
  // A duration can arrive before its reset or percentage. Bound it by
  // the same TTL, without treating it as a measurement or a reset.
  const current =
    value &&
    (active ||
      resetAt ||
      (!value.resetAt && fresh(value.reportedAtMs ?? observedAtMs, nowMs)));
  return {
    windowSeconds: current ? value.windowSeconds : null,
    reportedAtMs: current
      ? (value.reportedAtMs ?? value.measuredAfterMs ?? observedAtMs)
      : undefined,
    measuredAfterMs: value?.measuredAfterMs,
    resetAt,
    amount: active,
    expired: amount ? !active : Boolean(value?.resetAt && !resetAt),
  };
}

type WindowState = ReturnType<typeof windowAt>;

// A carried zero stays visible on its own deadline. Only an amount from
// the current measurement can keep the snapshot fresh or share its age.
function measuredWithSnapshot(amount: Amount | undefined) {
  return amount !== undefined && !amount.carried;
}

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
    (measuredWithSnapshot(fiveHour.amount) ||
      measuredWithSnapshot(weekly.amount))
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
  readonly usage: SubscriptionUsageMetadata | null | undefined;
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

function differentDuration(
  previous: WindowState,
  incoming: SubscriptionUsageWindowMetadata,
) {
  return (
    previous.windowSeconds !== null &&
    incoming.windowSeconds !== null &&
    previous.windowSeconds !== incoming.windowSeconds
  );
}

// A reset can predate the latest metadata but still end the cycle in
// which the percentage was measured. It can only shorten that reading.
function boundAmount(
  previous: WindowState,
  current: SubscriptionUsageWindowMetadata | null,
  elapsed: readonly SubscriptionUsageWindowMetadata[],
) {
  const { amount, measuredAfterMs } = previous;
  if (!amount) {
    return undefined;
  }
  let deadline = amountDeadline(amount);
  let bounded = amount;
  for (const window of [current, ...elapsed]) {
    if (!window?.resetAt || differentDuration(previous, window)) {
      continue;
    }
    const reset = window.resetAt.getTime();
    if (
      reset >= (measuredAfterMs ?? amount.observedAtMs) &&
      reset <= deadline
    ) {
      deadline = reset;
      bounded = { ...amount, resetAt: window.resetAt.toISOString() };
    }
  }
  return bounded;
}

function matchWindow(
  previous: WindowState,
  candidates: readonly SubscriptionUsageWindowMetadata[],
  startedAtMs: number,
) {
  const { current, elapsed } = selectUsageWindow(
    candidates,
    startedAtMs,
    previous.reportedAtMs,
  );
  // An older cycle can bound the amount without superseding newer metadata.
  const ended = elapsed.find((window) => {
    if (current && differentDuration(previous, window)) {
      return false;
    }
    return (
      previous.reportedAtMs === undefined ||
      (window.resetAt !== null &&
        window.resetAt.getTime() >= previous.reportedAtMs)
    );
  });
  const update = current ?? ended;
  const replaced = update !== undefined && differentDuration(previous, update);
  const retireReset = replaced || ended !== undefined;
  const resetAt =
    update?.resetAt?.toISOString() ?? (retireReset ? null : previous.resetAt);
  return {
    update,
    resetAt,
    priorAmount: replaced ? undefined : boundAmount(previous, current, elapsed),
    retiredAmount: replaced && previous.amount !== undefined,
    replacedResetAt:
      retireReset || resetAt !== previous.resetAt ? previous.resetAt : null,
  };
}

function observeWindow(
  previous: WindowState,
  candidates: readonly SubscriptionUsageWindowMetadata[],
  startedAtMs: number,
  defaultWindowSeconds: number | null,
) {
  const { update, resetAt, priorAmount, retiredAmount, replacedResetAt } =
    matchWindow(previous, candidates, startedAtMs);
  // Only use Claude's nominal duration when the live window has none.
  const windowSeconds =
    update?.windowSeconds ??
    previous.windowSeconds ??
    (update ? defaultWindowSeconds : null);
  const elapsed = resetAt !== null && Date.parse(resetAt) <= startedAtMs;
  // The claim follows the report it read, even if this worker's clock
  // lags. A later metadata update must not move the amount's own bound.
  const reportedAtMs = update
    ? Math.max(startedAtMs, previous.reportedAtMs ?? startedAtMs)
    : previous.reportedAtMs;
  return {
    windowSeconds,
    resetAt,
    elapsed,
    measured:
      update && !elapsed && hasPercentage(update)
        ? {
            ...usageWindow(windowSeconds, resetAt, update),
            measuredAfterMs:
              reportedAtMs !== startedAtMs ? reportedAtMs : undefined,
          }
        : null,
    priorAmount,
    retiredAmount,
    priorMeasuredAfterMs: previous.measuredAfterMs,
    reportedAtMs,
    reported: Boolean(update?.resetAt),
    replacedResetAt,
  };
}

type ObservedWindow = ReturnType<typeof observeWindow>;

function storeWindow(
  window: ObservedWindow,
  refreshed: ObservedSubscription | undefined,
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
  let amount = priorAmount;
  if (refreshed) {
    amount =
      priorAmount?.remainingPercent === 0 &&
      amountDeadline(priorAmount) > refreshed.startedAtMs
        ? { ...priorAmount, carried: true }
        : undefined;
  }
  if (!amount && !resetAt && windowSeconds === null) {
    return null;
  }
  const shared = measuredWithSnapshot(amount) && amount?.resetAt === resetAt;
  return {
    ...usageWindow(windowSeconds, resetAt, shared ? amount : undefined),
    reportedAtMs: window.reportedAtMs,
    measuredAfterMs: amount && window.priorMeasuredAfterMs,
    priorAmount: shared ? undefined : amount,
  };
}

interface ResetWindow {
  readonly windowSeconds: number | null;
  readonly resetAt: string | null;
  readonly reported?: boolean;
  readonly replacedResetAt?: string | null;
}

function selectWindowReset(
  type: string,
  primary: ResetWindow | null,
  secondary: ResetWindow | null,
) {
  if (type === "codex-oauth-token") {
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

function retainedResetFields(
  account: AccountRow,
  nowMs: number,
  short: ResetWindow | null,
  long: ResetWindow | null,
) {
  const next = account.subscriptionNextResetAt;
  if (!next || next.getTime() <= nowMs) {
    return undefined;
  }
  const selected = next.toISOString();
  if (
    short?.replacedResetAt === selected ||
    long?.replacedResetAt === selected
  ) {
    return undefined;
  }
  // Preserve the selected period when both windows share a deadline.
  // A later duration can fill in a missing label for that same deadline.
  return {
    subscriptionNextResetAt: selected,
    subscriptionResetPeriod:
      account.subscriptionResetPeriod ??
      selectWindowReset(
        account.type,
        short?.resetAt === selected ? short : null,
        long?.resetAt === selected ? long : null,
      ).subscriptionResetPeriod,
  };
}

// Clients can reconstruct a window from this pair even without a percentage.
// Check at publication and again after other accounts have finished loading.
function subscriptionResetFields(
  account: AccountRow,
  nowMs: number,
  short: ResetWindow | null = null,
  long: ResetWindow | null = null,
) {
  function live(window: ResetWindow | null) {
    return window?.resetAt && Date.parse(window.resetAt) > nowMs
      ? window
      : null;
  }
  const primary = live(short);
  const secondary = live(long);
  // A newly reported deadline takes priority only while it remains valid.
  if (primary?.reported || secondary?.reported) {
    return selectWindowReset(
      account.type,
      primary?.reported ? primary : null,
      secondary?.reported ? secondary : null,
    );
  }
  const retained = retainedResetFields(account, nowMs, short, long);
  if (retained) {
    return retained;
  }
  return selectWindowReset(account.type, primary, secondary);
}

function mergeUsage(
  stored: StoredSubscription,
  nowMs: number,
  observation?: ObservedSubscription,
) {
  const usage = observation?.usage;
  if (!observation || !usage) {
    return {
      subscriptionUsage: stored.snapshot?.subscriptionUsage,
      refreshed: undefined,
      invalidated: false,
      reset: undefined,
    };
  }
  // Keep windows valid at admission. A reset during I/O must still make
  // the next request due even though it is omitted from this response.
  const { startedAtMs } = observation;
  const claude = stored.account.type === "claude-code-oauth-token";
  const short = observeWindow(
    windowAt(stored, "fiveHour", startedAtMs),
    usage.fiveHour,
    startedAtMs,
    claude ? FIVE_HOUR_SECONDS : null,
  );
  const long = observeWindow(
    windowAt(stored, "weekly", startedAtMs),
    usage.weekly,
    startedAtMs,
    claude ? WEEK_SECONDS : null,
  );
  const refreshed = short.measured || long.measured ? observation : undefined;
  return {
    refreshed,
    invalidated: short.retiredAmount || long.retiredAmount,
    reset: subscriptionResetFields(stored.account, nowMs, short, long),
    subscriptionUsage: {
      fiveHour: storeWindow(short, refreshed),
      weekly: storeWindow(long, refreshed),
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

// Ordinary reads may tie the previous version but must not roll it back.
// Forced reads advance it. Neither adjustment sets a reading's lifetime.
function publishedAt(prior: Date | null, refreshed?: ObservedSubscription) {
  if (!refreshed) {
    return prior;
  }
  const { forceRefresh, startedAtMs } = refreshed;
  if (!prior) {
    return new Date(startedAtMs);
  }
  const minimum = prior.getTime() + (forceRefresh ? 1 : 0);
  return new Date(Math.max(startedAtMs, minimum));
}

// The last attempt and the last measurement can differ across any
// number of failed or partial refreshes. A new measurement replaces both.
export function subscriptionUsageReadId(account: AccountRow) {
  const last = account.subscriptionUsageCache?.lastRead;
  return last?.outcome === "refreshed" ? last.id : last?.retainedUsageId;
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
  const { subscriptionUsage, refreshed, invalidated, reset } = mergeUsage(
    stored,
    nowMs,
    observed,
  );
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
    // or retired measurement fresh by dropping the window that made it due.
    lastRead: {
      id: args.readId,
      retainedUsageId: refreshed ? undefined : subscriptionUsageReadId(account),
      outcome: refreshed
        ? "refreshed"
        : !invalidated && freshQuota(stored, nowMs)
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
      ...subscriptionResetFields(account, nowMs),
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
    ...subscriptionResetFields(
      account,
      nowMs,
      snapshot?.subscriptionUsage?.fiveHour,
      snapshot?.subscriptionUsage?.weekly,
    ),
    ...quotaFields(stored, usage !== undefined, nowMs),
    subscriptionCredits: subscriptionCredits(account.type, credits.balance),
    subscriptionResetCredits: credits.count?.value,
    subscriptionResetCreditsNextExpiresAt: credits.detail?.expiry ?? null,
  };
}
