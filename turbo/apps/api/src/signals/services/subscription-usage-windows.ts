import type { SubscriptionUsageWindowMetadata } from "./model-provider-subscription-usage.types";

const MINUTE_SECONDS = 60;
const HOUR_SECONDS = 60 * MINUTE_SECONDS;
const DAY_SECONDS = 24 * HOUR_SECONDS;
export const FIVE_HOUR_SECONDS = 5 * HOUR_SECONDS;
export const WEEK_SECONDS = 7 * DAY_SECONDS;

// An explicit duration can retire an earlier window even without a reading.
// Apply the provider's default only after checking for reported fields.
export function providerUsageWindow(args: {
  readonly usedPercent: number | null | undefined;
  readonly resetAt: Date | null;
  readonly windowSeconds: number | null | undefined;
  readonly defaultWindowSeconds?: number;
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
    windowSeconds: windowSeconds ?? args.defaultWindowSeconds ?? null,
  };
}

// Keep the provider's preference order among readings. Use a duration alone
// only when none of the candidates supplies a percentage or deadline.
export function selectUsageWindow(
  candidates: readonly (SubscriptionUsageWindowMetadata | null)[],
) {
  let durationOnly: SubscriptionUsageWindowMetadata | null = null;
  for (const window of candidates) {
    if (!window) {
      continue;
    }
    if (window.usedPercent !== null || window.resetAt !== null) {
      return window;
    }
    durationOnly ??= window;
  }
  return durationOnly;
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

// Prefer the longest window, then the earliest reset. Connect uses provider
// dates and the account cache uses the corresponding serialized windows.
export function codexResetWindow<
  T extends {
    readonly windowSeconds: number | null;
    readonly resetAt: Date | string | null;
  },
>(primary: T | null, secondary: T | null): T | null {
  if (!primary || !secondary) {
    return primary ?? secondary;
  }
  const duration =
    (primary.windowSeconds ?? 0) - (secondary.windowSeconds ?? 0);
  if (duration !== 0) {
    return duration > 0 ? primary : secondary;
  }
  return secondary.resetAt &&
    (!primary.resetAt ||
      new Date(secondary.resetAt) < new Date(primary.resetAt))
    ? secondary
    : primary;
}
