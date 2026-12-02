import { now } from "../../lib/time.ts";
import { i18n } from "../../i18n/index.ts";

const MINUTE_MS = 60 * 1000;
const HOUR_MS = 60 * MINUTE_MS;
const DAY_MS = 24 * HOUR_MS;
const WEEK_MS = 7 * DAY_MS;

interface SubscriptionUsageResetFormat {
  readonly absoluteResetText: string;
  readonly absoluteText: string;
  readonly relativeText: string;
  readonly tooltipTitle: string;
}

interface InvalidSubscriptionUsageResetFormat {
  readonly fallbackText: string;
}

type SubscriptionUsageResetDisplay =
  InvalidSubscriptionUsageResetFormat | SubscriptionUsageResetFormat;

export function formatSubscriptionUsageReset(
  resetAt: string | null,
  dateFormat: Intl.DateTimeFormat,
  numberFormat: Intl.NumberFormat,
): SubscriptionUsageResetDisplay | null {
  const text = resetAt?.trim();
  if (!text) {
    return null;
  }

  const date = new Date(text);
  if (Number.isNaN(date.getTime())) {
    return {
      fallbackText: i18n.t(
        ($) => {
          return $.settings.models.usage.resetsRaw;
        },
        { value: text },
      ),
    };
  }

  const absoluteText = dateFormat.format(date);
  const relativeText = formatRelativeResetTime(
    date.getTime() - now(),
    numberFormat,
  );

  return {
    absoluteResetText: i18n.t(
      ($) => {
        return $.settings.models.usage.resetsAt;
      },
      { date: absoluteText },
    ),
    absoluteText,
    relativeText,
    tooltipTitle: formatResetTooltipTitle(relativeText),
  };
}

interface ResetCreditExpiryDisplay {
  readonly relativeText: string;
  readonly date: Date;
}

/**
 * Reset credits are only worth a deadline while they are still redeemable, so
 * an absent, unparseable, or already-passed expiry renders nothing at all
 * rather than a stale "expired" label next to a positive credit count.
 */
export function formatCodexResetCreditExpiry(
  expiresAt: string | null | undefined,
  numberFormat: Intl.NumberFormat,
): ResetCreditExpiryDisplay | null {
  const text = expiresAt?.trim();
  if (!text) {
    return null;
  }

  const date = new Date(text);
  if (Number.isNaN(date.getTime())) {
    return null;
  }

  const remainingMs = date.getTime() - now();
  if (remainingMs <= 0) {
    return null;
  }

  return {
    relativeText: formatRelativeResetTime(remainingMs, numberFormat),
    date,
  };
}

function resetTimePassed(): string {
  return i18n.t(($) => {
    return $.settings.models.usage.resetTimePassed;
  });
}

function formatResetTooltipTitle(relativeText: string): string {
  if (relativeText === resetTimePassed()) {
    return i18n.t(($) => {
      return $.settings.models.usage.resetTimePassedTitle;
    });
  }
  return i18n.t(
    ($) => {
      return $.settings.models.usage.resetsRelative;
    },
    { relative: relativeText },
  );
}

function formatRelativeResetTime(
  remainingMs: number,
  numberFormat: Intl.NumberFormat,
): string {
  if (remainingMs <= 0) {
    return resetTimePassed();
  }
  if (remainingMs < MINUTE_MS) {
    return i18n.t(($) => {
      return $.settings.models.usage.inLessThanMinute;
    });
  }

  const totalMinutes = Math.floor(remainingMs / MINUTE_MS);
  if (remainingMs < HOUR_MS) {
    return i18n.t(
      ($) => {
        return $.settings.models.usage.inMinutes;
      },
      { minutes: numberFormat.format(totalMinutes) },
    );
  }

  const totalHours = Math.floor(remainingMs / HOUR_MS);
  if (remainingMs < DAY_MS) {
    const minutes = Math.floor((remainingMs % HOUR_MS) / MINUTE_MS);
    if (minutes > 0) {
      return i18n.t(
        ($) => {
          return $.settings.models.usage.inHoursMinutes;
        },
        {
          hours: numberFormat.format(totalHours),
          minutes: numberFormat.format(minutes),
        },
      );
    }
    return i18n.t(
      ($) => {
        return $.settings.models.usage.inHours;
      },
      { hours: numberFormat.format(totalHours) },
    );
  }

  const totalDays = Math.floor(remainingMs / DAY_MS);
  if (remainingMs < WEEK_MS) {
    const hours = Math.floor((remainingMs % DAY_MS) / HOUR_MS);
    if (hours > 0) {
      return i18n.t(
        ($) => {
          return $.settings.models.usage.inDaysHours;
        },
        {
          days: numberFormat.format(totalDays),
          hours: numberFormat.format(hours),
        },
      );
    }
  }

  return i18n.t(
    ($) => {
      return $.settings.models.usage.inDays;
    },
    { days: numberFormat.format(totalDays) },
  );
}
