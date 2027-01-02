import type { ReactNode } from "react";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import { Button, Popover, PopoverContent, PopoverTrigger } from "@okouai/ui";
import { CircleDashed } from "lucide-react";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";

import { formatCompactChatTimestamp } from "../../../../i18n/format.ts";
import {
  fallbackSubscriptionUsage,
  subscriptionUsageDisplayWindows,
  subscriptionUsageWindowRemainingPercent,
  type SubscriptionUsageDisplayWindow,
} from "../../../../lib/subscription-usage-windows.ts";
import {
  mediumDateTimeFormat$,
  monthDayTimeFormat$,
  numberFormat$,
  timeFormat$,
  zonedDateTimeFormat$,
} from "../../../../signals/locale-formatters.ts";
import {
  formatCodexResetCreditExpiry,
  formatSubscriptionUsageReset,
} from "../../subscription-usage-format.ts";

type SubscriptionUsage = NonNullable<
  ModelProviderResponse["subscriptionUsage"]
>;
type SubscriptionUsageWindow = NonNullable<SubscriptionUsage["fiveHour"]>;

function formatUsagePercent(value: number | null): string | null {
  if (value === null || !Number.isFinite(value)) {
    return null;
  }
  const rounded = Math.round(value * 10) / 10;
  return Number.isInteger(rounded) ? `${rounded}%` : `${rounded.toFixed(1)}%`;
}

function usageTone(remainingPercent: number | null) {
  if (remainingPercent !== null && remainingPercent < 20) {
    return {
      ringClassName: "stroke-red-500",
      ringTrackClassName: "stroke-red-500/15",
    };
  }
  if (remainingPercent !== null && remainingPercent < 50) {
    return {
      ringClassName: "stroke-amber-500",
      ringTrackClassName: "stroke-amber-500/15",
    };
  }
  return {
    ringClassName: "stroke-emerald-500",
    ringTrackClassName: "stroke-emerald-500/15",
  };
}

export function SubscriptionUsageUpdatedAt({
  timestamp,
  compact = false,
}: {
  readonly compact?: boolean;
  readonly timestamp: string | null | undefined;
}) {
  const { t } = useTranslation();
  const format = useGet(zonedDateTimeFormat$);
  const time = useGet(timeFormat$);
  const monthDay = useGet(monthDayTimeFormat$);
  const monthDayYear = useGet(mediumDateTimeFormat$);
  if (!timestamp) {
    return null;
  }
  const date = new Date(timestamp);
  if (Number.isNaN(date.getTime())) {
    return null;
  }
  const updated = (value: string) => {
    return t(
      ($) => {
        return $.settings.accountMenu.subscriptions.updated;
      },
      { date: value },
    );
  };
  const full = updated(format.format(date));
  return (
    <time
      dateTime={timestamp}
      aria-label={compact ? full : undefined}
      className="text-xs tabular-nums text-muted-foreground"
    >
      {compact
        ? updated(
            formatCompactChatTimestamp(timestamp, {
              time,
              monthDay,
              monthDayYear,
            }),
          )
        : full}
    </time>
  );
}

export function SubscriptionResetCreditExpiry({
  account,
}: {
  readonly account: ModelProviderResponse;
}) {
  const { t } = useTranslation();
  const dateFormat = useGet(zonedDateTimeFormat$);
  const numberFormat = useGet(numberFormat$);
  const expiry =
    account.type === "codex-oauth-token" &&
    (account.subscriptionResetCredits ?? 0) > 0
      ? formatCodexResetCreditExpiry(
          account.subscriptionResetCreditsNextExpiresAt,
          numberFormat,
        )
      : null;
  return expiry ? (
    <div className="text-xs text-muted-foreground">
      {t(
        ($) => {
          return $.chat.subscriptionReset.expiresAt;
        },
        { time: dateFormat.format(expiry.date) },
      )}
    </div>
  ) : null;
}

export function SubscriptionUsageRings({
  account,
  identity,
  details,
}: {
  readonly account: ModelProviderResponse;
  readonly identity: string;
  readonly details: ReactNode;
}) {
  const windows = subscriptionUsageDisplayWindows(
    fallbackSubscriptionUsage(account),
  );
  const waitingForCodex =
    account.type === "codex-oauth-token" &&
    !account.subscriptionNextResetAt &&
    !account.subscriptionResetPeriod &&
    !account.lastRefreshErrorCode;
  if (
    !windows.length &&
    !account.subscriptionUsageCachedAt &&
    !waitingForCodex
  ) {
    return <span className="text-xs text-muted-foreground">—</span>;
  }

  const long = windows.find((item) => {
    return item.kind === "week" || item.kind === "month";
  });
  const short = windows.find((item) => {
    return item.kind === "fiveHour";
  });
  const items = windows.length ? windows : [null];
  return (
    <span className="flex min-w-0 shrink-0 flex-wrap items-center justify-start gap-1.5">
      <Popover>
        {({ payload }) => {
          // An open Unknown can resolve to a lone 5h limit. Keep following
          // that period if a week arrives. Otherwise 5h has its own popover.
          const plan =
            payload === "fiveHour"
              ? short
              : (long ?? (payload === "unknown" ? short : undefined));
          return items.map((item) => {
            const ring = (
              <SubscriptionUsageRing
                key="plan"
                account={account}
                identity={identity}
                item={item}
                details={details}
              />
            );
            if (!item || item === plan) {
              return ring;
            }
            const key = item.kind === "model" ? `model:${item.key}` : item.kind;
            return <Popover key={key}>{ring}</Popover>;
          });
        }}
      </Popover>
    </span>
  );
}

function modelRingShortLabel(label: string): string {
  const initial = [...label.trim()][0];
  return initial ? initial.toUpperCase() : "?";
}

function useSubscriptionWindowLabels(
  item: SubscriptionUsageDisplayWindow | null,
): readonly [string, string] {
  const { t } = useTranslation();
  if (!item) {
    return [
      t(($) => {
        return $.chat.subscriptionReset.unknown;
      }),
      "?",
    ];
  }
  switch (item.kind) {
    case "model": {
      return [
        t(
          ($) => {
            return $.settings.models.personal.status.modelWeekly;
          },
          {
            model: item.label,
          },
        ),
        modelRingShortLabel(item.label),
      ];
    }
    case "month": {
      return [
        t(($) => {
          return $.settings.models.personal.status.month;
        }),
        t(($) => {
          return $.settings.models.personal.status.monthShort;
        }),
      ];
    }
    case "week": {
      return [
        t(($) => {
          return $.settings.models.personal.status.week;
        }),
        t(($) => {
          return $.settings.models.personal.status.weekShort;
        }),
      ];
    }
    case "fiveHour": {
      return [
        t(($) => {
          return $.settings.models.personal.status.fiveHour;
        }),
        t(($) => {
          return $.settings.models.personal.status.fiveHourShort;
        }),
      ];
    }
  }
}

function SubscriptionUsageRing({
  account,
  identity,
  item,
  details,
}: {
  readonly account: ModelProviderResponse;
  readonly identity: string;
  readonly item: SubscriptionUsageDisplayWindow | null;
  readonly details: ReactNode;
}) {
  const { t } = useTranslation();
  const [label, shortLabel] = useSubscriptionWindowLabels(item);
  const remaining = item
    ? subscriptionUsageWindowRemainingPercent(item.window)
    : null;
  const ariaLabel = item
    ? t(
        ($) => {
          return $.settings.accountMenu.subscriptions.usageRemaining;
        },
        { provider: identity, window: label },
      )
    : label;
  const hint =
    !item && !account.subscriptionUsageCachedAt
      ? t(($) => {
          return $.settings.models.personal.usageUpdatesOnUse;
        })
      : undefined;
  return (
    <>
      <PopoverTrigger
        payload={item?.kind ?? "unknown"}
        openOnHover
        delay={240}
        closeDelay={180}
        render={
          <Button
            variant="quiet"
            size={item ? "icon-xs" : "sm"}
            aria-label={ariaLabel}
            aria-description={hint}
            className={
              item
                ? "shrink-0 p-0 pointer-coarse:size-9 [&_svg]:size-7 h-8 w-auto gap-1 rounded-lg pr-1 text-xs font-medium text-foreground tabular-nums pointer-coarse:w-auto"
                : "max-w-full gap-1 rounded-lg py-0 pr-1 pl-0 text-xs font-medium whitespace-normal [&_svg]:size-7"
            }
          />
        }
      >
        {item ? (
          <span
            role="progressbar"
            aria-label={ariaLabel}
            aria-valuemin={0}
            aria-valuemax={100}
            aria-valuenow={remaining ?? undefined}
            className="relative flex size-7 items-center justify-center"
          >
            <SubscriptionUsageRingGraphic
              shortLabel={shortLabel}
              remaining={remaining}
              tone={usageTone(remaining)}
            />
          </span>
        ) : (
          <span
            aria-hidden="true"
            className="relative flex size-7 shrink-0 items-center justify-center font-semibold"
          >
            <CircleDashed
              className="absolute inset-0 opacity-60"
              strokeWidth={1.5}
            />
            {shortLabel}
          </span>
        )}
        <span>{item ? (formatUsagePercent(remaining) ?? "—") : label}</span>
      </PopoverTrigger>
      <PopoverContent
        aria-label={ariaLabel}
        side={item ? "bottom" : "top"}
        align={item ? "end" : "center"}
        className={
          item
            ? "max-h-[var(--available-height)] w-80 max-w-[var(--available-width)] space-y-2 overflow-y-auto overscroll-contain text-sm wrap-anywhere"
            : "w-fit max-w-[var(--available-width)] rounded-lg px-3 py-2 text-xs wrap-anywhere"
        }
      >
        {item ? (
          <>
            <SubscriptionUsageWindowDetails
              label={label}
              window={item.window}
            />
            {details}
          </>
        ) : (
          (hint ?? (
            <div className="space-y-1">
              <SubscriptionUsageResetTooltip
                resetAt={account.subscriptionNextResetAt ?? null}
              />
              <SubscriptionUsageUpdatedAt
                timestamp={account.subscriptionUsageCachedAt}
              />
            </div>
          ))
        )}
      </PopoverContent>
    </>
  );
}

function SubscriptionUsageRingGraphic({
  shortLabel,
  remaining,
  tone,
}: {
  readonly shortLabel: string;
  readonly remaining: number | null;
  readonly tone: ReturnType<typeof usageTone>;
}) {
  const progress =
    remaining === null ? 0 : Math.min(100, Math.max(0, remaining));
  return (
    <>
      <svg
        aria-hidden="true"
        viewBox="0 0 28 28"
        className="h-7 w-7 -rotate-90"
      >
        <circle
          cx="14"
          cy="14"
          r="11"
          fill="none"
          strokeWidth="3"
          className={tone.ringTrackClassName}
        />
        <circle
          cx="14"
          cy="14"
          r="11"
          fill="none"
          pathLength="100"
          strokeDasharray="100"
          strokeDashoffset={100 - progress}
          strokeLinecap="round"
          strokeWidth="3"
          className={`${tone.ringClassName} transition-[stroke-dashoffset]`}
        />
      </svg>
      <span className="absolute max-w-5 truncate text-[7px] font-semibold leading-none text-muted-foreground">
        {shortLabel}
      </span>
    </>
  );
}

function SubscriptionUsageWindowDetails({
  label,
  window,
}: {
  readonly label: string;
  readonly window: SubscriptionUsageWindow;
}) {
  return (
    <div>
      <div className="flex items-center justify-between gap-4">
        <span className="font-medium text-foreground">{label}</span>
      </div>
      <SubscriptionUsageResetTooltip resetAt={window.resetAt} />
    </div>
  );
}

function SubscriptionUsageResetTooltip({
  resetAt,
}: {
  readonly resetAt: string | null;
}) {
  const { t } = useTranslation();
  const dateFormat = useGet(zonedDateTimeFormat$);
  const numberFormat = useGet(numberFormat$);
  const reset = formatSubscriptionUsageReset(resetAt, dateFormat, numberFormat);
  if (reset === null) {
    return (
      <div className="mt-1 text-xs text-muted-foreground">
        {t(($) => {
          return $.settings.accountMenu.subscriptions.resetTimeUnavailable;
        })}
      </div>
    );
  }
  if ("fallbackText" in reset) {
    return (
      <div className="mt-1 text-xs text-muted-foreground">
        {reset.fallbackText}
      </div>
    );
  }
  return (
    <div className="mt-1 space-y-0.5">
      <div className="text-xs font-medium text-foreground">
        {reset.tooltipTitle}
      </div>
      <div className="text-xs text-muted-foreground">{reset.absoluteText}</div>
    </div>
  );
}
