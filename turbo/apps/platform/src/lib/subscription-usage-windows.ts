import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

type SubscriptionUsage = NonNullable<
  ModelProviderResponse["subscriptionUsage"]
>;
type SubscriptionUsageWindow = NonNullable<SubscriptionUsage["fiveHour"]>;

const FIVE_HOUR_WINDOW_SECONDS = 18_000;
const WEEK_WINDOW_SECONDS = 604_800;

type SubscriptionPeriod = "fiveHour" | "week" | "month";

export function subscriptionUsagePlaceholders(
  type: ModelProviderResponse["type"],
  view: "settings" | "menu",
) {
  return type === "grok" || (view === "menu" && type === "codex-oauth-token")
    ? ["primary"]
    : ["primary", "secondary"];
}

export type SubscriptionUsageDisplayWindow =
  | {
      readonly kind: SubscriptionPeriod;
      readonly window: SubscriptionUsageWindow;
    }
  | {
      readonly kind: "model";
      readonly key: string;
      readonly label: string;
      readonly window: SubscriptionUsageWindow;
    };

export function fallbackSubscriptionUsage(
  provider: ModelProviderResponse,
): SubscriptionUsage | null {
  if (subscriptionUsageDisplayWindows(provider.subscriptionUsage).length > 0) {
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
  readonly kind: SubscriptionPeriod;
  readonly window: SubscriptionUsageWindow;
}[] {
  const fiveHour = usage?.fiveHour;
  const weekly = usage?.weekly;
  // Both windows constrain availability; an exhausted week blocks 5h usage.
  const weekExhausted = isWeekExhausted(weekly);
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
    { kind: "month" as const, window: usage?.monthly ?? null },
  ].filter(
    (
      item,
    ): item is {
      kind: SubscriptionPeriod;
      window: SubscriptionUsageWindow;
    } => {
      // The period can be known before the first percentage or reset time.
      return item.window !== null;
    },
  );
}

function subscriptionUsageModelWindows(
  usage: SubscriptionUsage | null | undefined,
): readonly Extract<SubscriptionUsageDisplayWindow, { kind: "model" }>[] {
  const weekly = usage?.weekly;
  // Model-scoped weekly limits draw from the shared weekly pool, so an
  // exhausted overall week also blocks them. Exhausting a single model window
  // does not block the overall 5h or weekly windows.
  const weekExhausted = isWeekExhausted(weekly);
  return (usage?.modelWindows ?? [])
    .map((window) => {
      const resetAt =
        !isValidResetAt(window.resetAt) && isValidResetAt(weekly?.resetAt)
          ? weekly.resetAt
          : window.resetAt;
      return {
        kind: "model" as const,
        key: window.key,
        label: window.label,
        window: {
          usedPercent: weekExhausted ? 100 : window.usedPercent,
          remainingPercent: weekExhausted ? 0 : window.remainingPercent,
          resetAt,
          windowSeconds: window.windowSeconds,
        },
      };
    })
    .filter((item) => {
      return isVisibleWindow(item.window);
    });
}

export function subscriptionUsageDisplayWindows(
  usage: SubscriptionUsage | null | undefined,
): readonly SubscriptionUsageDisplayWindow[] {
  return [
    ...subscriptionUsageWindows(usage),
    ...subscriptionUsageModelWindows(usage),
  ];
}

interface LimitingSubscriptionUsageWindow {
  readonly kind: SubscriptionPeriod;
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
 * A tie goes to the longer period. The account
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

function isWeekExhausted(
  weekly: SubscriptionUsageWindow | null | undefined,
): boolean {
  const weeklyRemaining = remainingPercent(weekly);
  return (
    weeklyRemaining !== null &&
    Number.isFinite(weeklyRemaining) &&
    weeklyRemaining <= 0
  );
}

function isVisibleWindow(
  window: SubscriptionUsageWindow | null,
): window is SubscriptionUsageWindow {
  return (
    window !== null &&
    (window.remainingPercent !== null ||
      window.usedPercent !== null ||
      window.resetAt !== null)
  );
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
