import type {
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";

const MINUTE_SECONDS = 60;
const HOUR_SECONDS = 60 * MINUTE_SECONDS;
const DAY_SECONDS = 24 * HOUR_SECONDS;
export const FIVE_HOUR_SECONDS = 5 * HOUR_SECONDS;
export const WEEK_SECONDS = 7 * DAY_SECONDS;

export function providerUsageWindow(args: {
  readonly usedPercent: number | null | undefined;
  readonly resetAt: Date | null;
  readonly windowSeconds: number | null | undefined;
}): SubscriptionUsageWindowMetadata | null {
  const usedPercent =
    typeof args.usedPercent === "number" && Number.isFinite(args.usedPercent)
      ? Math.min(100, Math.max(0, args.usedPercent))
      : null;
  if (usedPercent === null && args.resetAt === null) {
    return null;
  }
  const windowSeconds =
    typeof args.windowSeconds === "number" &&
    Number.isFinite(args.windowSeconds)
      ? args.windowSeconds
      : null;
  return {
    usedPercent,
    remainingPercent: usedPercent === null ? null : 100 - usedPercent,
    resetAt: args.resetAt,
    windowSeconds,
  };
}

// Pick the first live measured window, falling back to a live reset-only window.
export function selectLiveWindow<T extends SubscriptionUsageWindowMetadata>(
  candidates: readonly T[],
  nowMs: number,
): T | null {
  let resetOnly: T | null = null;
  for (const window of candidates) {
    if (window.resetAt !== null && window.resetAt.getTime() <= nowMs) {
      continue;
    }
    if (window.usedPercent !== null) {
      return window;
    }
    resetOnly ??= window;
  }
  return resetOnly;
}

// Claude and Google identify fixed slots. Prefer a reported weekly reset.
export function fixedWindowReset<T extends Date | string>(
  fiveHour: T | null | undefined,
  weekly: T | null | undefined,
) {
  if (weekly) {
    return {
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: weekly,
    };
  }
  if (fiveHour) {
    return {
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: fiveHour,
    };
  }
  return undefined;
}

export function codexWindowPeriod(
  seconds: number | null | undefined,
): string | null {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds)) {
    return null;
  }
  if (seconds === WEEK_SECONDS) {
    return "weekly";
  }
  if (seconds === DAY_SECONDS) {
    return "daily";
  }
  if (seconds === HOUR_SECONDS) {
    return "hourly";
  }
  if (seconds % WEEK_SECONDS === 0) {
    return `${seconds / WEEK_SECONDS}-week window`;
  }
  if (seconds % DAY_SECONDS === 0) {
    return `${seconds / DAY_SECONDS}-day window`;
  }
  if (seconds % HOUR_SECONDS === 0) {
    return `${seconds / HOUR_SECONDS}-hour window`;
  }
  if (seconds % MINUTE_SECONDS === 0) {
    return `${seconds / MINUTE_SECONDS}-minute window`;
  }
  return `${seconds}-second window`;
}

// Prefer the longest window with a reset, then the earliest reset.
export function codexResetWindow<
  T extends {
    readonly windowSeconds: number | null;
    readonly resetAt: Date | string | null;
  },
>(primary: T | null, secondary: T | null): T | null {
  const left = primary?.resetAt ? primary : null;
  const right = secondary?.resetAt ? secondary : null;
  if (!left?.resetAt || !right?.resetAt) {
    return left ?? right;
  }
  const duration = (left.windowSeconds ?? 0) - (right.windowSeconds ?? 0);
  if (duration !== 0) {
    return duration > 0 ? left : right;
  }
  return new Date(right.resetAt) < new Date(left.resetAt) ? right : left;
}

// Known durations identify their slot regardless of provider order.
// Other durations and missing durations follow primary/secondary order.
export function codexUsageFromWindows(
  primary: SubscriptionUsageWindowMetadata | null,
  secondary: SubscriptionUsageWindowMetadata | null,
  nowMs: number,
): SubscriptionUsageMetadata | null {
  function forPeriod(
    seconds: number,
    positional: SubscriptionUsageWindowMetadata | null,
  ): SubscriptionUsageWindowMetadata | null {
    const candidates = [primary, secondary].filter(
      (window): window is SubscriptionUsageWindowMetadata => {
        return window !== null && window.windowSeconds === seconds;
      },
    );
    if (
      positional &&
      positional.windowSeconds !== FIVE_HOUR_SECONDS &&
      positional.windowSeconds !== WEEK_SECONDS
    ) {
      candidates.push(positional);
    }
    return selectLiveWindow(candidates, nowMs);
  }
  const fiveHour = forPeriod(FIVE_HOUR_SECONDS, primary);
  const weekly = forPeriod(WEEK_SECONDS, secondary);
  if (!fiveHour && !weekly) {
    return null;
  }
  return { fiveHour, weekly };
}
