import type {
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";

const MINUTE_SECONDS = 60;
const HOUR_SECONDS = 60 * MINUTE_SECONDS;
const DAY_SECONDS = 24 * HOUR_SECONDS;
export const FIVE_HOUR_SECONDS = 5 * HOUR_SECONDS;
export const WEEK_SECONDS = 7 * DAY_SECONDS;

// An explicit duration can retire an earlier window even without a reading.
// Keep omitted durations unknown until the cache matches the live window.
export function providerUsageWindow(args: {
  readonly usedPercent: number | null | undefined;
  readonly resetAt: Date | null;
  readonly windowSeconds: number | null | undefined;
}): SubscriptionUsageWindowMetadata | null {
  const usedPercent =
    typeof args.usedPercent === "number"
      ? Math.min(100, Math.max(0, args.usedPercent))
      : null;
  const windowSeconds = args.windowSeconds ?? null;
  if (usedPercent === null && args.resetAt === null && windowSeconds === null) {
    return null;
  }
  return {
    usedPercent,
    remainingPercent: usedPercent === null ? null : 100 - usedPercent,
    resetAt: args.resetAt,
    windowSeconds,
  };
}

// Rank only live readings. An elapsed reset can still end an earlier
// measurement, independently of which candidate describes the next cycle.
export function selectUsageWindow(
  candidates: readonly SubscriptionUsageWindowMetadata[],
  startedAtMs: number,
  reportedAtMs?: number,
) {
  let reading: SubscriptionUsageWindowMetadata | null = null;
  let durationOnly: SubscriptionUsageWindowMetadata | null = null;
  const elapsed: SubscriptionUsageWindowMetadata[] = [];
  for (const window of candidates) {
    const reset = window.resetAt?.getTime();
    if (
      reset !== undefined &&
      (reset <= startedAtMs ||
        (reportedAtMs !== undefined && reset < reportedAtMs))
    ) {
      elapsed.push(window);
    } else if (window.usedPercent !== null || window.resetAt !== null) {
      reading ??= window;
    } else {
      durationOnly ??= window;
    }
  }
  return { current: reading ?? durationOnly, elapsed };
}

// Sign-in has no prior measurement to reconcile.
export function currentUsageWindows(
  usage: SubscriptionUsageMetadata | null | undefined,
  nowMs: number,
) {
  const fiveHour = selectUsageWindow(usage?.fiveHour ?? [], nowMs).current;
  const weekly = selectUsageWindow(usage?.weekly ?? [], nowMs).current;
  return { fiveHour, weekly };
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

// Prefer the longest window with a reset, then the earliest reset. Connect
// uses provider dates and the account cache uses serialized windows.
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
