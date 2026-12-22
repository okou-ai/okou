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

// Keep the most recent details. An older report can still establish that
// the previous balance expired before the next set of details was captured.
function creditExpiryFields(
  prior: StoredSnapshot,
  observed: ObservedSubscription,
) {
  const { snapshot, startedAtMs } = observed;
  const previousAt = prior?.resetCreditExpiryObservedAtMs ?? 0;
  const newer = startedAtMs > previousAt;
  const earlierExpiry = newer
    ? prior?.subscriptionResetCreditsNextExpiresAt
    : snapshot.subscriptionResetCreditsNextExpiresAt;
  const deadline = earlierExpiry ? Date.parse(earlierExpiry) : 0;
  const crossed =
    deadline > (prior?.resetCreditCountValidFromMs ?? 0) &&
    deadline <= Math.max(startedAtMs, previousAt);
  if (!newer && !crossed) {
    return;
  }
  return {
    ...(newer
      ? {
          resetCreditExpiryObservedAtMs: startedAtMs,
          subscriptionResetCreditsNextExpiresAt:
            snapshot.subscriptionResetCreditsNextExpiresAt,
        }
      : {}),
    ...(crossed ? { resetCreditCountValidFromMs: deadline } : {}),
  };
}

function creditCountObservedAt({ snapshot, cachedAtMs }: StoredSubscription) {
  return Math.max(cachedAtMs ?? 0, snapshot?.metadataObservedAtMs ?? 0);
}

function quotaFields(
  { account, snapshot, cachedAtMs }: StoredSubscription,
  { usage, startedAtMs }: ObservedSubscription,
  nowMs: number,
) {
  if (!usage || startedAtMs <= (cachedAtMs ?? 0)) {
    return;
  }
  const short = serializeWindow(usage.fiveHour, startedAtMs);
  const week = serializeWindow(usage.weekly, startedAtMs);
  const models = serializeModelWindows(usage.modelWindows, startedAtMs);
  if (
    !hasPercentage(short) &&
    !hasPercentage(week) &&
    !models.some(hasPercentage)
  ) {
    const reset = resetFromWindows(account, short, week, nowMs);
    return reset ? { reset, usage: undefined } : undefined;
  }

  // A prior shared Claude week must not mask a new set of model quotas.
  const prior =
    account.type === "claude-code-oauth-token"
      ? undefined
      : snapshot?.subscriptionUsage;
  const fiveHour = resolveWindow(short, prior?.fiveHour, nowMs);
  const weekly = resolveWindow(week, prior?.weekly, nowMs);
  const modelWindows = resolveModelWindows(models, prior?.modelWindows, nowMs);
  const reset =
    resetFromWindows(account, fiveHour, weekly, nowMs) ??
    accountResetFields(account, nowMs);
  return {
    reset,
    usage: {
      fiveHour,
      weekly,
      ...(modelWindows.length > 0 ? { modelWindows } : {}),
    },
  };
}

function profileFields(
  { account, snapshot: prior }: StoredSubscription,
  { snapshot, startedAtMs }: ObservedSubscription,
) {
  const planType = boundedText(snapshot.planType, PLAN_TYPE_MAX_LENGTH);
  if (account.type === "antigravity") {
    if (planType && startedAtMs > (prior?.metadataObservedAtMs ?? 0)) {
      return { planType, metadataObservedAtMs: startedAtMs };
    }
    return;
  }
  if (
    (!planType && !snapshot.workspaceName) ||
    startedAtMs <= (prior?.profileObservedAtMs ?? 0)
  ) {
    return;
  }
  return {
    ...(planType ? { planType } : {}),
    ...(snapshot.workspaceName
      ? { workspaceName: snapshot.workspaceName }
      : {}),
    profileObservedAtMs: startedAtMs,
  };
}

function creditFields(
  stored: StoredSubscription,
  observed: ObservedSubscription,
  measured: boolean,
) {
  if (stored.account.type !== "codex-oauth-token") {
    return;
  }
  const { snapshot, startedAtMs } = observed;
  if (snapshot.subscriptionResetCreditsNextExpiresAt !== undefined) {
    return creditExpiryFields(stored.snapshot, observed);
  }
  if (
    startedAtMs <= creditCountObservedAt(stored) ||
    (!measured &&
      !isPresent(snapshot.subscriptionCredits) &&
      !isPresent(snapshot.subscriptionResetCredits))
  ) {
    return;
  }
  const zeroClearsExpiry =
    snapshot.subscriptionResetCredits === 0 &&
    startedAtMs >= (stored.snapshot?.resetCreditExpiryObservedAtMs ?? 0);
  return {
    metadataObservedAtMs: startedAtMs,
    subscriptionCredits: snapshot.subscriptionCredits ?? null,
    subscriptionResetCredits: snapshot.subscriptionResetCredits ?? null,
    ...(zeroClearsExpiry
      ? {
          subscriptionResetCreditsNextExpiresAt: null,
          resetCreditExpiryObservedAtMs: startedAtMs,
        }
      : {}),
  };
}

export function subscriptionCacheUpdate(args: {
  readonly account: AccountRow;
  readonly observed?: ObservedSubscription;
  readonly nowMs: number;
  readonly backoff: ReturnType<typeof activeUsageBackoff>;
}) {
  const { account, observed, nowMs, backoff } = args;
  const stored = storedSubscription(account);
  const prior = stored.snapshot;
  if (!observed) {
    return { subscriptionUsageCache: { ...prior, ...backoff } };
  }

  const quota = quotaFields(stored, observed, nowMs);
  const profile = profileFields(stored, observed);
  const credits = creditFields(stored, observed, quota?.usage !== undefined);
  if (!quota && !profile && !credits) {
    return null;
  }
  return {
    planType: profile?.planType,
    ...persistedResetColumns(quota?.reset),
    subscriptionUsageCachedAt: quota?.usage
      ? new Date(observed.startedAtMs)
      : account.subscriptionUsageCachedAt,
    subscriptionUsageCache: {
      ...prior,
      ...quota?.reset,
      subscriptionUsage: quota?.usage ?? prior?.subscriptionUsage,
      ...profile,
      ...credits,
      ...backoff,
    },
  };
}

function visibleCredits(stored: StoredSubscription, nowMs: number) {
  const { account, snapshot } = stored;
  const countAt = creditCountObservedAt(stored);
  const count = snapshot?.subscriptionResetCredits;
  const expiry = snapshot?.subscriptionResetCreditsNextExpiresAt;
  const deadline = expiry ? Date.parse(expiry) : 0;
  const expired =
    countAt < (snapshot?.resetCreditCountValidFromMs ?? 0) ||
    (countAt < deadline && deadline <= nowMs);
  return {
    subscriptionCredits: subscriptionCreditsField(
      account.type,
      snapshot?.subscriptionCredits,
    ),
    subscriptionResetCredits:
      count && expired ? undefined : (count ?? undefined),
    subscriptionResetCreditsNextExpiresAt:
      count && !expired && deadline > countAt ? expiry : null,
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
    ...visibleCredits(stored, nowMs),
  };
}
