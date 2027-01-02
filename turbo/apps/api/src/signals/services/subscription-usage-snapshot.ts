import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageSchema,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  grokUsageAt,
  type GrokUsageReport,
} from "@okouai/api-contracts/contracts/grok-usage";
import { number, object, string } from "zod";

import type { AccountRow, UsageRow } from "./subscription-usage-storage";
import { activeRetryAfter } from "./subscription-usage-backoff";
import { accountResponse } from "./model-provider-account.service";
import type {
  ObservedSubscription,
  SubscriptionModelUsageWindowMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  codexResetWindow,
  codexWindowPeriod,
  fixedWindowReset,
} from "./subscription-usage-windows";

type UsageWindow = NonNullable<
  NonNullable<ModelProviderResponse["subscriptionUsage"]>["fiveHour"]
>;
type ModelUsageWindow = NonNullable<
  NonNullable<ModelProviderResponse["subscriptionUsage"]>["modelWindows"]
>[number];

const PLAN_TYPE_MAX_LENGTH = 32;
const SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH = 64;

const usageSnapshotSchema = object({
  metadataObservedAtMs: number().optional(),
  lastUsageRequestAtMs: number().optional(),
  planType: string().nullable().optional(),
  workspaceName: string().nullable().optional(),
  profileObservedAtMs: number().optional(),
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

export function isSubscriptionQuotaLow(
  cache: UsageRow["subscriptionUsageCache"],
  nowMs: number,
): boolean {
  const usage = usageSnapshotSchema.safeParse(cache).data?.subscriptionUsage;
  const weekly = liveWindow(usage?.weekly, nowMs)?.remainingPercent;
  const monthly = liveWindow(usage?.monthly, nowMs)?.remainingPercent;
  const fiveHour = liveWindow(usage?.fiveHour, nowMs)?.remainingPercent;
  return (
    (typeof weekly === "number" && weekly < 1) ||
    (typeof monthly === "number" && monthly < 1) ||
    (typeof fiveHour === "number" && fiveHour < 5)
  );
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

function storedUsage(type: string, shared: UsageRow | null) {
  return {
    type,
    snapshot: shared
      ? usageSnapshotSchema.safeParse(shared.subscriptionUsageCache).data
      : undefined,
    observedAtMs: shared?.subscriptionUsageCachedAt?.getTime(),
    subscriptionResetPeriod: shared?.subscriptionResetPeriod ?? null,
    subscriptionNextResetAt: shared?.subscriptionNextResetAt,
  };
}

type StoredSubscription = ReturnType<typeof storedUsage>;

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

function usageResetFields(
  stored: StoredSubscription,
  nowMs: number,
  fiveHour: UsageWindow | null = null,
  weekly: UsageWindow | null = null,
) {
  if (
    stored.type !== "claude-code-oauth-token" &&
    stored.subscriptionNextResetAt &&
    stored.subscriptionNextResetAt.getTime() > nowMs
  ) {
    return {
      subscriptionResetPeriod: stored.subscriptionResetPeriod,
      subscriptionNextResetAt: stored.subscriptionNextResetAt.toISOString(),
    };
  }
  return selectWindowReset(
    stored.type,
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

function resetFromWindows(
  type: string,
  fiveHour: UsageWindow | null,
  weekly: UsageWindow | null,
  nowMs: number,
) {
  const liveFiveHour = liveWindow(fiveHour, nowMs);
  const liveWeekly = liveWindow(weekly, nowMs);
  if (liveFiveHour?.resetAt || liveWeekly?.resetAt) {
    return selectWindowReset(type, liveFiveHour, liveWeekly);
  }
  return undefined;
}

function isPresent<T>(value: T | null | undefined): value is T {
  return value !== null && value !== undefined;
}

// Keep the most recent details. An older report can still establish that
// the previous balance expired before the next set of details was captured.
function creditExpiryFields(
  prior: StoredSubscription["snapshot"],
  observed: ObservedSubscription,
) {
  const { subscriptionResetCreditsNextExpiresAt, observedAtMs } = observed;
  const previousAt = prior?.resetCreditExpiryObservedAtMs ?? 0;
  const newer = observedAtMs > previousAt;
  const earlierExpiry = newer
    ? prior?.subscriptionResetCreditsNextExpiresAt
    : subscriptionResetCreditsNextExpiresAt;
  const deadline = earlierExpiry ? Date.parse(earlierExpiry) : 0;
  const crossed =
    deadline > (prior?.resetCreditCountValidFromMs ?? 0) &&
    deadline <= Math.max(observedAtMs, previousAt);
  if (!newer && !crossed) {
    return;
  }
  return {
    ...(newer
      ? {
          resetCreditExpiryObservedAtMs: observedAtMs,
          subscriptionResetCreditsNextExpiresAt,
        }
      : {}),
    ...(crossed ? { resetCreditCountValidFromMs: deadline } : {}),
  };
}

function creditCountObservedAt({ snapshot, observedAtMs }: StoredSubscription) {
  return Math.max(observedAtMs ?? 0, snapshot?.metadataObservedAtMs ?? 0);
}

function quotaFields(
  stored: StoredSubscription,
  { subscriptionUsage: usage, observedAtMs }: ObservedSubscription,
  nowMs: number,
) {
  if (!usage || observedAtMs <= (stored.observedAtMs ?? 0)) {
    return;
  }
  const short = serializeWindow(usage.fiveHour, observedAtMs);
  const week = serializeWindow(usage.weekly, observedAtMs);
  const models = serializeModelWindows(usage.modelWindows, observedAtMs);
  if (
    !hasPercentage(short) &&
    !hasPercentage(week) &&
    !models.some(hasPercentage)
  ) {
    const reset = resetFromWindows(stored.type, short, week, nowMs);
    return reset ? { reset, usage: undefined } : undefined;
  }

  // A prior shared Claude week must not mask a new set of model quotas.
  const prior =
    stored.type === "claude-code-oauth-token"
      ? undefined
      : stored.snapshot?.subscriptionUsage;
  const fiveHour = resolveWindow(short, prior?.fiveHour, nowMs);
  const weekly = resolveWindow(week, prior?.weekly, nowMs);
  const modelWindows = resolveModelWindows(models, prior?.modelWindows, nowMs);
  const reset =
    resetFromWindows(stored.type, fiveHour, weekly, nowMs) ??
    usageResetFields(stored, nowMs);
  return {
    reset,
    usage: {
      fiveHour,
      weekly,
      ...(modelWindows.length > 0 ? { modelWindows } : {}),
    },
  };
}

function normalizedProfile({
  planType: plan,
  workspaceName: rawWorkspaceName,
}: {
  readonly planType?: string | null;
  readonly workspaceName?: string | null;
}) {
  const planType = boundedText(plan, PLAN_TYPE_MAX_LENGTH);
  const workspaceName = rawWorkspaceName?.trim() || undefined;
  return planType || workspaceName ? { planType, workspaceName } : undefined;
}

function profileFields(
  stored: StoredSubscription,
  observed: ObservedSubscription,
) {
  const profile = normalizedProfile(observed);
  if (
    !profile ||
    observed.observedAtMs <= (stored.snapshot?.profileObservedAtMs ?? 0)
  ) {
    return;
  }
  return {
    ...(profile.planType ? { planType: profile.planType } : {}),
    ...(profile.workspaceName ? { workspaceName: profile.workspaceName } : {}),
    profileObservedAtMs: observed.observedAtMs,
  };
}

function creditFields(
  stored: StoredSubscription,
  observed: ObservedSubscription,
  measured: boolean,
) {
  if (stored.type !== "codex-oauth-token") {
    return;
  }
  const { observedAtMs } = observed;
  if (observed.subscriptionResetCreditsNextExpiresAt !== undefined) {
    return creditExpiryFields(stored.snapshot, observed);
  }
  if (
    observedAtMs <= creditCountObservedAt(stored) ||
    (!measured &&
      !isPresent(observed.subscriptionCredits) &&
      !isPresent(observed.subscriptionResetCredits))
  ) {
    return;
  }
  const zeroClearsExpiry =
    observed.subscriptionResetCredits === 0 &&
    observedAtMs >= (stored.snapshot?.resetCreditExpiryObservedAtMs ?? 0);
  return {
    metadataObservedAtMs: observedAtMs,
    subscriptionCredits: observed.subscriptionCredits ?? null,
    subscriptionResetCredits: observed.subscriptionResetCredits ?? null,
    ...(zeroClearsExpiry
      ? {
          subscriptionResetCreditsNextExpiresAt: null,
          resetCreditExpiryObservedAtMs: observedAtMs,
        }
      : {}),
  };
}

function hasObservedCodexCredits(
  codex: boolean,
  observed: ObservedSubscription,
): boolean {
  return (
    codex &&
    observed.subscriptionResetCreditsNextExpiresAt === undefined &&
    (isPresent(observed.subscriptionCredits) ||
      isPresent(observed.subscriptionResetCredits))
  );
}

// A member can authenticate after a sibling published a fresher snapshot.
// Advance that binding's clock without overwriting the shared quota.
function credentialObservation(
  account: Pick<AccountRow, "type" | "subscriptionUsageCache">,
  observed: ObservedSubscription,
) {
  const local = account.subscriptionUsageCache;
  const { observedAtMs } = observed;
  const codex = account.type === "codex-oauth-token";
  const quota =
    Boolean(observed.subscriptionUsage) &&
    observedAtMs > (local?.quotaObservedAtMs ?? 0);
  const profile =
    Boolean(normalizedProfile(observed)) &&
    observedAtMs > (local?.profileObservedAtMs ?? 0);
  const credits =
    hasObservedCodexCredits(codex, observed) &&
    observedAtMs > (local?.creditObservedAtMs ?? 0);
  const confirmed = codex && !local?.codexWorkspaceConfirmed;
  if (!quota && !profile && !credits && !confirmed) {
    return;
  }
  return {
    ...(quota && { quotaObservedAtMs: observedAtMs }),
    ...(profile && { profileObservedAtMs: observedAtMs }),
    ...(credits && { creditObservedAtMs: observedAtMs }),
    ...(confirmed && { codexWorkspaceConfirmed: true }),
  };
}

function grokObservation(
  shared: UsageRow | null,
  { planType, period, resetAt, subscriptionUsage }: GrokUsageReport,
  observedAtMs: number,
) {
  const prior = shared?.subscriptionUsageCache;
  const quotaAt = shared?.subscriptionUsageCachedAt?.getTime();
  // A tier stored with its billing window has the same observation time.
  // Retain it when the next billing response omits the tier.
  const profileAt =
    prior?.profileObservedAtMs ?? (prior?.planType ? quotaAt : undefined);
  const updatePlan = planType !== null && observedAtMs > (profileAt ?? 0);
  const updateQuota =
    (period !== null || resetAt !== null) && observedAtMs > (quotaAt ?? 0);
  if (!updatePlan && !updateQuota) {
    return null;
  }
  return {
    binding: null,
    shared: {
      subscriptionUsageCache: {
        ...prior,
        profileObservedAtMs: updatePlan ? observedAtMs : profileAt,
        ...(updatePlan && { planType }),
        ...(updateQuota && { subscriptionUsage }),
      },
      // Replace a calendar period as a unit so a new period cannot inherit
      // the previous one's exhaustion or reset time.
      ...(updateQuota && {
        subscriptionUsageCachedAt: new Date(observedAtMs),
        subscriptionResetPeriod: period,
        subscriptionNextResetAt: resetAt,
      }),
    },
  };
}

export function applySubscriptionObservation(
  account: Pick<AccountRow, "type" | "subscriptionUsageCache">,
  shared: UsageRow | null,
  observed: ObservedSubscription,
  nowMs: number,
) {
  if (observed.grokUsage) {
    return grokObservation(shared, observed.grokUsage, observed.observedAtMs);
  }

  const stored = storedUsage(account.type, shared);
  const prior = stored.snapshot;
  const quota = quotaFields(stored, observed, nowMs);
  const profile = profileFields(stored, observed);
  const credits = creditFields(stored, observed, quota?.usage !== undefined);
  const evidence = credentialObservation(account, observed);
  if (!quota && !profile && !credits && !evidence) {
    return null;
  }
  return {
    binding: {
      subscriptionUsageCache: {
        ...account.subscriptionUsageCache,
        ...evidence,
        usageAuthRetryAfterMs: activeRetryAfter(
          account.subscriptionUsageCache?.usageAuthRetryAfterMs,
          nowMs,
        ),
      },
    },
    shared: {
      ...persistedResetColumns(quota?.reset),
      subscriptionUsageCachedAt: quota?.usage
        ? new Date(observed.observedAtMs)
        : shared?.subscriptionUsageCachedAt,
      subscriptionUsageCache: {
        ...prior,
        subscriptionUsage: quota?.usage ?? prior?.subscriptionUsage,
        ...profile,
        ...credits,
        usageRetryAfterMs: activeRetryAfter(
          shared?.subscriptionUsageCache.usageRetryAfterMs,
          nowMs,
        ),
      },
    },
  };
}

function visibleCredits(stored: StoredSubscription, nowMs: number) {
  const { type, snapshot } = stored;
  const countAt = creditCountObservedAt(stored);
  const count = snapshot?.subscriptionResetCredits;
  const expiry = snapshot?.subscriptionResetCreditsNextExpiresAt;
  const deadline = expiry ? Date.parse(expiry) : 0;
  const expired =
    countAt < (snapshot?.resetCreditCountValidFromMs ?? 0) ||
    (countAt < deadline && deadline <= nowMs);
  return {
    subscriptionCredits: subscriptionCreditsField(
      type,
      snapshot?.subscriptionCredits,
    ),
    subscriptionResetCredits:
      count && expired ? undefined : (count ?? undefined),
    subscriptionResetCreditsNextExpiresAt:
      count && !expired && deadline > countAt ? expiry : null,
  };
}

function usageBeforeReset(
  usage: ModelProviderResponse["subscriptionUsage"],
  observedAt: string | null,
  nowMs: number,
) {
  if (!usage || !observedAt) {
    return;
  }
  const windows = [usage.fiveHour, usage.weekly, ...(usage.modelWindows ?? [])];
  if (
    windows.some((window) => {
      return hasPercentage(window) && windowExpired(window, nowMs);
    })
  ) {
    return { ...usage, observedAt };
  }
}

function accountWithSharedProfile(
  account: AccountRow,
  snapshot: StoredSubscription["snapshot"],
): AccountRow {
  const profile = snapshot ? normalizedProfile(snapshot) : undefined;
  return {
    ...account,
    accountEmail:
      account.subscriptionUsageCache?.accountEmail ?? account.accountEmail,
    workspaceName: profile?.workspaceName ?? account.workspaceName,
    planType: profile?.planType ?? account.planType,
  };
}

export function subscriptionResponse(
  account: AccountRow,
  shared: UsageRow | null,
  nowMs: number,
): ModelProviderResponse {
  const stored = storedUsage(account.type, shared);
  if (account.needsReconnect) {
    return {
      ...accountResponse(account),
      ...usageResetFields(stored, nowMs),
      subscriptionCredits: subscriptionCreditsField(account.type, null),
      subscriptionUsageCachedAt: null,
    };
  }

  const usage = stored.snapshot?.subscriptionUsage;
  if (account.type === "grok") {
    // The capture time belongs to the allowance, independent of the plan.
    return {
      ...accountResponse(account),
      ...usageResetFields(stored, nowMs),
      planType: stored.snapshot?.planType ?? null,
      ...grokUsageAt(usage, shared?.subscriptionUsageCachedAt, nowMs),
    };
  }
  const fiveHour = liveWindow(usage?.fiveHour, nowMs);
  const weekly = liveWindow(usage?.weekly, nowMs);
  const modelWindows = (usage?.modelWindows ?? [])
    .map((window) => {
      return liveWindow(window, nowMs);
    })
    .filter((window): window is ModelUsageWindow => {
      return window !== null;
    });
  const hasVisibleUsage = [fiveHour, weekly, ...modelWindows].some(
    hasPercentage,
  );

  const observedAt = shared?.subscriptionUsageCachedAt?.toISOString() ?? null;
  return {
    ...accountResponse(accountWithSharedProfile(account, stored.snapshot)),
    ...usageResetFields(stored, nowMs, usage?.fiveHour, usage?.weekly),
    subscriptionUsage: hasVisibleUsage
      ? {
          fiveHour,
          weekly,
          ...(modelWindows.length > 0 ? { modelWindows } : {}),
        }
      : null,
    subscriptionUsageCachedAt: hasVisibleUsage ? observedAt : null,
    subscriptionUsageBeforeReset: usageBeforeReset(usage, observedAt, nowMs),
    ...visibleCredits(stored, nowMs),
  };
}
