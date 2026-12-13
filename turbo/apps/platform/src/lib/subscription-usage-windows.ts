import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

type SubscriptionUsage = NonNullable<
  ModelProviderResponse["subscriptionUsage"]
>;
type SubscriptionUsageWindow = NonNullable<SubscriptionUsage["fiveHour"]>;

const FIVE_HOUR_WINDOW_SECONDS = 18_000;
const WEEK_WINDOW_SECONDS = 604_800;

export function fallbackSubscriptionUsage(
  provider: ModelProviderResponse,
): SubscriptionUsage | null {
  if (subscriptionUsageWindows(provider.subscriptionUsage).length > 0) {
    return provider.subscriptionUsage ?? null;
  }
  if (provider.needsReconnect) {
    return null;
  }

  const resetAt = provider.subscriptionNextResetAt?.trim();
  if (!resetAt) {
    return null;
  }

  switch (provider.subscriptionResetPeriod?.trim().toLowerCase()) {
    case "weekly": {
      return {
        fiveHour: null,
        weekly: {
          usedPercent: null,
          remainingPercent: null,
          resetAt,
          windowSeconds: WEEK_WINDOW_SECONDS,
        },
      };
    }
    case "5-hour window": {
      return {
        fiveHour: {
          usedPercent: null,
          remainingPercent: null,
          resetAt,
          windowSeconds: FIVE_HOUR_WINDOW_SECONDS,
        },
        weekly: null,
      };
    }
    default: {
      return null;
    }
  }
}

export function subscriptionUsageWindows(
  usage: SubscriptionUsage | null | undefined,
): readonly {
  readonly kind: "fiveHour" | "week";
  readonly window: SubscriptionUsageWindow;
}[] {
  const fiveHour = usage?.fiveHour;
  const weekly = usage?.weekly;
  const weeklyRemaining = remainingPercent(weekly);
  // Both windows constrain availability; an exhausted week blocks 5h usage.
  const weekExhausted =
    weeklyRemaining !== null &&
    Number.isFinite(weeklyRemaining) &&
    weeklyRemaining <= 0;
  const resetAt =
    !isValidResetAt(fiveHour?.resetAt) && isValidResetAt(weekly?.resetAt)
      ? weekly.resetAt
      : (fiveHour?.resetAt ?? null);

  return [
    {
      kind: "fiveHour" as const,
      window: fiveHour
        ? {
            ...fiveHour,
            remainingPercent: weekExhausted ? 0 : fiveHour.remainingPercent,
            usedPercent: weekExhausted ? 100 : fiveHour.usedPercent,
            resetAt,
          }
        : null,
    },
    { kind: "week" as const, window: weekly ?? null },
  ].filter(
    (
      item,
    ): item is {
      kind: "fiveHour" | "week";
      window: SubscriptionUsageWindow;
    } => {
      const window = item.window;
      return (
        window !== null &&
        (window.remainingPercent !== null ||
          window.usedPercent !== null ||
          window.resetAt !== null)
      );
    },
  );
}

interface LimitingSubscriptionUsageWindow {
  readonly kind: "fiveHour" | "week";
  readonly window: SubscriptionUsageWindow;
  /** Clamped to 0-100; null while the provider reports no percentage. */
  readonly remainingPercent: number | null;
}

/** A window's remaining share, clamped to 0-100; null while it reports none. */
export function subscriptionUsageWindowRemainingPercent(
  window: SubscriptionUsageWindow,
): number | null {
  const raw = remainingPercent(window);
  return raw !== null && Number.isFinite(raw)
    ? Math.min(100, Math.max(0, raw))
    : null;
}

/**
 * The window that limits the account right now: the one with the least left.
 * A tie goes to the week, because it takes longer to come back. The account
 * menu names it with its reset time once the plan runs low, and the composer
 * names it beside its percent.
 */
export function limitingSubscriptionUsageWindow(
  usage: SubscriptionUsage | null | undefined,
): LimitingSubscriptionUsageWindow | null {
  let limiting: LimitingSubscriptionUsageWindow | null = null;
  for (const { kind, window } of subscriptionUsageWindows(usage)) {
    const remaining = subscriptionUsageWindowRemainingPercent(window);
    if (
      limiting === null ||
      (remaining !== null &&
        (limiting.remainingPercent === null ||
          remaining <= limiting.remainingPercent))
    ) {
      limiting = { kind, window, remainingPercent: remaining };
    }
  }
  return limiting;
}

function remainingPercent(window: SubscriptionUsageWindow | null | undefined) {
  if (!window) {
    return null;
  }
  return (
    window.remainingPercent ??
    (window.usedPercent === null ? null : 100 - window.usedPercent)
  );
}

function isValidResetAt(value: string | null | undefined): value is string {
  return !!value?.trim() && !Number.isNaN(Date.parse(value));
}

export function formatSubscriptionPlan(
  provider: ModelProviderResponse,
): string | null {
  const plan = provider.planType?.trim();
  if (!plan) {
    return null;
  }
  return plan.charAt(0).toUpperCase() + plan.slice(1);
}
