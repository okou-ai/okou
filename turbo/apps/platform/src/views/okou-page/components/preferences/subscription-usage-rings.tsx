import type { ReactNode } from "react";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import {
  Button,
  Popover,
  PopoverContent,
  PopoverTrigger,
  cn,
} from "@okouai/ui";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";

import { i18n } from "../../../../i18n/index.ts";
import { formatCompactChatTimestamp } from "../../../../i18n/format.ts";
import {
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

export function formatAccountUsageReset(
  provider: ModelProviderResponse,
  dateFormat: Intl.DateTimeFormat,
  numberFormat: Intl.NumberFormat,
) {
  const liveUsage =
    provider.subscriptionUsage &&
    subscriptionUsageDisplayWindows(provider.subscriptionUsage).length > 0
      ? provider.subscriptionUsage
      : null;
  const resetAt =
    liveUsage !== null
      ? (liveUsage.fiveHour?.resetAt ??
        liveUsage.weekly?.resetAt ??
        liveUsage.modelWindows?.find((window) => {
          return window.resetAt !== null;
        })?.resetAt ??
        null)
      : provider.needsReconnect
        ? null
        : (provider.subscriptionNextResetAt ?? null);
  return formatSubscriptionUsageReset(resetAt, dateFormat, numberFormat);
}

function unknownUsageWindows(): readonly SubscriptionUsageDisplayWindow[] {
  return [
    {
      kind: "fiveHour",
      window: {
        usedPercent: null,
        remainingPercent: null,
        resetAt: null,
        windowSeconds: 18_000,
      },
    },
    {
      kind: "week",
      window: {
        usedPercent: null,
        remainingPercent: null,
        resetAt: null,
        windowSeconds: 604_800,
      },
    },
  ];
}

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
      fillClassName: "fill-red-500",
      ringClassName: "stroke-red-500",
      ringTrackClassName: "stroke-red-500/15",
      textClassName: "text-red-600 dark:text-red-400",
    };
  }
  if (remainingPercent !== null && remainingPercent < 50) {
    return {
      fillClassName: "fill-amber-500",
      ringClassName: "stroke-amber-500",
      ringTrackClassName: "stroke-amber-500/15",
      textClassName: "text-amber-600 dark:text-amber-400",
    };
  }
  return {
    fillClassName: "fill-emerald-500",
    ringClassName: "stroke-emerald-500",
    ringTrackClassName: "stroke-emerald-500/15",
    textClassName: "text-emerald-600 dark:text-emerald-400",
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
  className,
  identity,
  usage,
  details,
  showUnknown = false,
}: {
  readonly className?: string;
  readonly showUnknown?: boolean;
  readonly identity: string;
  readonly usage: SubscriptionUsage | null | undefined;
  readonly details: ReactNode;
}) {
  const knownWindows = subscriptionUsageDisplayWindows(usage);
  const windows =
    showUnknown && knownWindows.length === 0
      ? unknownUsageWindows()
      : knownWindows;
  if (windows.length === 0) {
    return null;
  }
  return (
    <span
      className={cn(
        "ml-auto flex min-w-16 shrink-0 items-center justify-end gap-1.5",
        className,
      )}
    >
      {windows.map((item) => {
        return (
          <SubscriptionUsageIndicator
            key={item.kind === "model" ? `model:${item.key}` : item.kind}
            identity={identity}
            item={item}
            details={details}
          />
        );
      })}
    </span>
  );
}

function modelRingShortLabel(label: string): string {
  const initial = [...label.trim()][0];
  return initial ? initial.toUpperCase() : "?";
}

function usageWindowLabel(item: SubscriptionUsageDisplayWindow) {
  return item.kind === "model"
    ? i18n.t(
        ($) => {
          return $.settings.models.personal.status.modelWeekly;
        },
        { model: item.label },
      )
    : item.kind === "week"
      ? i18n.t(($) => {
          return $.settings.models.personal.status.week;
        })
      : i18n.t(($) => {
          return $.settings.models.personal.status.fiveHour;
        });
}

export function SubscriptionUsageIndicator({
  identity,
  item,
  meterLabel,
  details,
}: {
  readonly identity: string;
  readonly item: SubscriptionUsageDisplayWindow;
  readonly meterLabel?: ReactNode;
  readonly details: ReactNode;
}) {
  const { t } = useTranslation();
  const { window } = item;
  const label = usageWindowLabel(item);
  const shortLabel =
    item.kind === "model"
      ? modelRingShortLabel(item.label)
      : item.kind === "week"
        ? t(($) => {
            return $.settings.models.personal.status.weekShort;
          })
        : t(($) => {
            return $.settings.models.personal.status.fiveHourShort;
          });
  const remaining = subscriptionUsageWindowRemainingPercent(window);
  const tone = usageTone(remaining);
  const ariaLabel = t(
    ($) => {
      return $.settings.accountMenu.subscriptions.usageRemaining;
    },
    { provider: identity, window: label },
  );
  return (
    <Popover>
      <PopoverTrigger
        openOnHover
        delay={240}
        closeDelay={180}
        render={
          <Button
            variant="quiet"
            size="icon-xs"
            aria-label={ariaLabel}
            className={cn(
              meterLabel === undefined
                ? "shrink-0 rounded-full p-0 pointer-coarse:size-9 [&_svg]:size-7"
                : "h-auto min-h-10 w-full min-w-0 items-end rounded-md p-0 pb-1 text-foreground [&_svg]:size-full whitespace-normal pointer-coarse:h-auto pointer-coarse:min-h-11 pointer-coarse:w-full",
            )}
          />
        }
      >
        <span
          role="progressbar"
          aria-label={ariaLabel}
          aria-valuemin={0}
          aria-valuemax={100}
          aria-valuenow={remaining ?? undefined}
          className={
            meterLabel !== undefined
              ? "block w-full min-w-0"
              : "relative flex size-7 items-center justify-center"
          }
        >
          {meterLabel !== undefined ? (
            <SubscriptionUsageMeter label={meterLabel} remaining={remaining} />
          ) : (
            <SubscriptionUsageRingGraphic
              shortLabel={shortLabel}
              remaining={remaining}
              tone={tone}
            />
          )}
        </span>
      </PopoverTrigger>
      <PopoverContent
        aria-label={ariaLabel}
        side="bottom"
        align="end"
        className="max-h-[var(--available-height)] w-80 max-w-[var(--available-width)] space-y-2 overflow-y-auto overscroll-contain text-sm wrap-anywhere"
      >
        <SubscriptionUsageWindowDetails
          item={item}
          inlinePercent={meterLabel !== undefined}
        />
        {details}
      </PopoverContent>
    </Popover>
  );
}

export function SubscriptionUsageMeter({
  label,
  remaining,
}: {
  readonly label: ReactNode;
  readonly remaining: number | null;
}) {
  const tone = usageTone(remaining);
  return (
    <span className="@container/meter flex h-full min-w-0 flex-col justify-end gap-1.5 text-left">
      <span className="flex min-w-0 flex-wrap items-baseline justify-between gap-x-1 @max-[8rem]/meter:flex-col">
        {label}
        <span
          className={cn(
            "text-sm font-semibold tabular-nums",
            remaining === null
              ? "font-normal text-muted-foreground"
              : remaining < 50 && tone.textClassName,
          )}
        >
          {formatUsagePercent(remaining) ?? "—"}
        </span>
      </span>
      <span
        className={cn(
          "flex items-center",
          remaining === null ? "h-px my-0.5" : "h-1",
        )}
      >
        <svg aria-hidden="true" className="size-full rounded-full bg-gray-400">
          {remaining !== null && (
            <rect
              width={`${String(remaining)}%`}
              height="100%"
              rx="2"
              className={tone.fillClassName}
            />
          )}
        </svg>
      </span>
    </span>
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

export function SubscriptionUsageWindowDetails({
  item,
  inlinePercent = false,
}: {
  readonly item: SubscriptionUsageDisplayWindow;
  readonly inlinePercent?: boolean;
}) {
  const { t } = useTranslation();
  const { window } = item;
  const label = usageWindowLabel(item);
  const remaining = subscriptionUsageWindowRemainingPercent(window);
  const tone = usageTone(remaining);
  const dateFormat = useGet(zonedDateTimeFormat$);
  const numberFormat = useGet(numberFormat$);
  const displayPercent = formatUsagePercent(remaining);
  const reset = formatSubscriptionUsageReset(
    window.resetAt,
    dateFormat,
    numberFormat,
  );
  return (
    <div>
      <div className="flex items-center justify-between gap-4">
        <span className="font-medium text-foreground">{label}</span>
        {!inlinePercent && (
          <span
            className={cn(
              "shrink-0 font-medium tabular-nums",
              remaining === null ? "text-muted-foreground" : tone.textClassName,
            )}
          >
            {displayPercent
              ? t(
                  ($) => {
                    return $.settings.models.personal.status.left;
                  },
                  { percent: displayPercent },
                )
              : "--"}
          </span>
        )}
      </div>
      <SubscriptionUsageResetTooltip reset={reset} />
    </div>
  );
}

function SubscriptionUsageResetTooltip({
  reset,
}: {
  readonly reset: ReturnType<typeof formatSubscriptionUsageReset>;
}) {
  const { t } = useTranslation();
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
