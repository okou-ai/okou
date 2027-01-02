import { isAccountAdditionEnabled } from "../../signals/okou-page/personal-accounts.ts";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadableState,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  Button,
  DropdownMenuItem,
  Skeleton,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  cn,
} from "@okouai/ui";
import { ChevronRight, RotateCcw } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  ACCOUNT_MENU_SUBSCRIPTION_PROVIDERS,
  confirmAccountMenuCodexUsageReset$,
  sidebarSubscriptionUsage$,
  type AccountMenuSubscriptionUsageRow,
  type AccountMenuSubscriptionUsageWindow,
} from "../../signals/okou-page/account-menu-subscriptions.ts";
import { openSidebarSubscriptionResetDialog$ } from "../../signals/okou-page/sidebar-subscription-entry.ts";
import {
  accountMenuCodexResetDialog$,
  setAccountMenuCodexResetDialog$,
} from "../../signals/okou-page/settings/personal-model-providers.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import {
  numberFormat$,
  percentFormat$,
  twoDecimalMaxFormat$,
  zonedDateTimeFormat$,
} from "../../signals/locale-formatters.ts";
import {
  subscriptionUsageDisplayWindows,
  subscriptionUsagePlaceholders,
  subscriptionUsageWindowRemainingPercent,
  type SubscriptionUsageDisplayWindow,
} from "../../lib/subscription-usage-windows.ts";
import { SubscriptionUsageUpdatedAt } from "./components/preferences/subscription-usage-rings.tsx";
import { CodexResetUsageDialog } from "./components/preferences/codex-reset-usage-dialog.tsx";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";
import { formatSubscriptionUsageReset } from "./subscription-usage-format.ts";
import { formatSubscriptionCredits } from "./subscription-credits-format.ts";

type SubscriptionUsageWindow = AccountMenuSubscriptionUsageWindow;

/** Below this much left, a window uses the low-usage color. */
const LOW_REMAINING_PERCENT = 20;

export function useSubscriptionUsageRows() {
  const usage = useLastLoadable(sidebarSubscriptionUsage$);
  return {
    loading: usage.state === "loading",
    rows: usage.state === "hasData" ? usage.data.rows : [],
  };
}

export function AccountMenuSubscriptionsPanel({
  loading,
  rows,
  onOpenUsage,
  resetControl = "menu",
}: {
  readonly loading: boolean;
  readonly rows: readonly AccountMenuSubscriptionUsageRow[];
  readonly onOpenUsage: () => void;
  readonly resetControl?: "menu" | "button";
}) {
  return (
    <div data-testid="account-menu-subscriptions">
      {loading && rows.length === 0 ? (
        <AccountMenuSubscriptionsSkeleton />
      ) : (
        <TooltipProvider delay={250}>
          <div
            className={cn("flex flex-col", resetControl === "menu" && "gap-1")}
          >
            {rows.map((row) => {
              return (
                <AccountMenuSubscriptionProviderSection
                  key={row.type}
                  row={row}
                  resetControl={resetControl}
                  onOpenUsage={onOpenUsage}
                />
              );
            })}
          </div>
        </TooltipProvider>
      )}
    </div>
  );
}

function AccountMenuSubscriptionsSkeleton() {
  const switches = useLastResolved(featureSwitches$);
  const providers = ACCOUNT_MENU_SUBSCRIPTION_PROVIDERS.filter(({ type }) => {
    return isAccountAdditionEnabled(type, switches);
  });
  return (
    <div className="flex flex-col gap-1" aria-hidden="true">
      {providers.map((provider) => {
        return (
          <div
            key={provider.type}
            className="flex flex-col gap-2 rounded-lg bg-nested-fill p-3"
          >
            <div className="flex h-5 items-center">
              <Skeleton className="h-3 w-20 rounded" />
            </div>
            {subscriptionUsagePlaceholders(provider.type, "menu").map(
              (kind) => {
                return (
                  <div key={kind} className="flex flex-col gap-1">
                    <div className="flex h-5 items-center justify-between">
                      <Skeleton className="h-3 w-20 rounded" />
                      <Skeleton className="h-3 w-14 rounded" />
                    </div>
                    <Skeleton className="h-1 rounded-full" />
                  </div>
                );
              },
            )}
          </div>
        );
      })}
    </div>
  );
}

function AccountMenuSubscriptionProviderSection({
  row,
  resetControl,
  onOpenUsage,
}: {
  readonly row: AccountMenuSubscriptionUsageRow;
  readonly resetControl: "menu" | "button";
  readonly onOpenUsage: () => void;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const twoDecimalMaxFormat = useGet(twoDecimalMaxFormat$);
  const isCodex = row.type === "codex-oauth-token";
  const { label } = row;
  const windows = subscriptionUsageDisplayWindows(row.usage).filter(
    ({ kind }) => {
      return !isCodex || kind === "week";
    },
  );
  const weekly = windows.find(({ kind }) => {
    return kind === "week";
  });
  const exhausted =
    isCodex &&
    weekly !== undefined &&
    subscriptionUsageWindowRemainingPercent(weekly.window) === 0;
  const resetCredits = row.resetCredits;
  const canReset =
    exhausted &&
    resetCredits !== null &&
    resetCredits !== undefined &&
    resetCredits > 0;
  const creditBalance = exhausted
    ? formatSubscriptionCredits(
        {
          type: row.type,
          subscriptionCredits: row.credits,
        },
        { number: numberFormat, twoDecimalMax: twoDecimalMaxFormat },
      )
    : null;
  const windowLabel = useSubscriptionUsageWindowLabel();
  const usageLabel = t(
    ($) => {
      return $.settings.accountMenu.subscriptions.usage;
    },
    { provider: label },
  );

  return (
    <section
      className={cn(
        "rounded-lg",
        resetControl === "button"
          ? "not-first:before:mx-3 not-first:before:my-1 not-first:before:block not-first:before:border-t not-first:before:border-border"
          : "overflow-hidden bg-nested-fill",
      )}
      aria-label={usageLabel}
    >
      <Tooltip>
        <TooltipTrigger
          render={subscriptionInformationTarget(resetControl, onOpenUsage)}
          aria-label={usageLabel}
        >
          <SubscriptionProviderHeading type={row.type} label={label} />
          <div className="flex flex-col gap-2">
            {windows.length === 0 && <SubscriptionUsageUnavailable row={row} />}
            {windows.map((item) => {
              return (
                <AccountMenuSubscriptionUsageBar
                  key={subscriptionUsageDisplayWindowKey(item)}
                  providerLabel={label}
                  windowLabel={windowLabel(item)}
                  window={item.window}
                />
              );
            })}
          </div>
          {(windows.length > 0 || !row.usage) && (
            <SubscriptionUsageUpdatedAt compact timestamp={row.usageCachedAt} />
          )}
          {creditBalance !== null && (
            <div className="flex items-center justify-between gap-2">
              <span className="text-muted-foreground">
                {t(($) => {
                  return $.settings.accountMenu.subscriptions.credits;
                })}
              </span>
              <span className="shrink-0 tabular-nums">
                {creditBalance.value}
              </span>
            </div>
          )}
        </TooltipTrigger>
        <SubscriptionResetTimes
          windows={windows}
          windowLabel={windowLabel}
          nextResetAt={row.nextResetAt}
        />
      </Tooltip>
      {canReset && (
        <AccountMenuCodexResetControl
          resetControl={resetControl}
          resetCredits={resetCredits}
        />
      )}
    </section>
  );
}

function SubscriptionUsageUnavailable({
  row,
}: {
  readonly row: AccountMenuSubscriptionUsageRow;
}) {
  const { t } = useTranslation();
  if (row.resetPassed) {
    return (
      <span className="text-muted-foreground">
        {t(($) => {
          return $.settings.models.usage.resetTimePassedTitle;
        })}
      </span>
    );
  }
  // Some ChatGPT plans have a short quota but no weekly quota for this menu.
  const short = row.usage?.fiveHour;
  const hasShortQuota =
    row.type === "codex-oauth-token" &&
    short &&
    subscriptionUsageWindowRemainingPercent(short) !== null;
  return (
    <span className="text-muted-foreground">
      {hasShortQuota
        ? t(($) => {
            return $.settings.accountMenu.subscriptions.weeklyUsageUnavailable;
          })
        : t(($) => {
            return $.settings.accountMenu.subscriptions.usageUnavailable;
          })}
    </span>
  );
}

function SubscriptionProviderHeading({
  type,
  label,
}: {
  readonly type: AccountMenuSubscriptionUsageRow["type"];
  readonly label: string;
}) {
  return (
    <h3 className="flex items-center gap-2 font-medium">
      <ProviderIcon type={type} size={16} />
      {label}
      <ChevronRight
        aria-hidden="true"
        strokeWidth={1.5}
        className="ml-auto size-4 shrink-0 text-muted-foreground"
      />
    </h3>
  );
}

function subscriptionInformationTarget(
  resetControl: "menu" | "button",
  onOpenUsage: () => void,
) {
  // This is a multi-line information block; all four sides share 12px padding.
  const informationClassName =
    "flex w-full flex-col items-stretch gap-2 rounded-lg p-3 text-left text-sm font-normal leading-5 outline-none hover:bg-state-hover focus-visible:bg-state-hover active:bg-state-pressed";

  if (resetControl === "menu") {
    return (
      <DropdownMenuItem
        onClick={onOpenUsage}
        className={informationClassName}
      />
    );
  }

  return (
    <button
      type="button"
      onClick={onOpenUsage}
      className={informationClassName}
    />
  );
}

function subscriptionUsageDisplayWindowKey(
  item: SubscriptionUsageDisplayWindow,
): string {
  return item.kind === "model" ? `model:${item.key}` : item.kind;
}

function useSubscriptionUsageWindowLabel() {
  const { t } = useTranslation();
  return (item: SubscriptionUsageDisplayWindow) => {
    if (item.kind === "model") {
      return t(
        ($) => {
          return $.settings.accountMenu.subscriptions.modelWeeklyLimit;
        },
        { model: item.label },
      );
    }
    if (item.kind === "month") {
      return t(($) => {
        return $.settings.accountMenu.subscriptions.monthlyLimit;
      });
    }
    return item.kind === "fiveHour"
      ? t(($) => {
          return $.settings.accountMenu.subscriptions.fiveHourLimit;
        })
      : t(($) => {
          return $.settings.accountMenu.subscriptions.weeklyLimit;
        });
  };
}

function resetHeadlineText(
  reset: ReturnType<typeof formatSubscriptionUsageReset>,
  unavailableText: string,
): string {
  if (reset === null) {
    return unavailableText;
  }
  return "fallbackText" in reset ? reset.fallbackText : reset.tooltipTitle;
}

function SubscriptionResetTimes({
  windows,
  windowLabel,
  nextResetAt,
}: {
  readonly windows: readonly SubscriptionUsageDisplayWindow[];
  readonly windowLabel: (item: SubscriptionUsageDisplayWindow) => string;
  readonly nextResetAt?: string | null;
}) {
  const { t } = useTranslation();
  const dateFormat = useGet(zonedDateTimeFormat$);
  const numberFormat = useGet(numberFormat$);
  const unavailableText = t(($) => {
    return $.settings.accountMenu.subscriptions.resetTimeUnavailable;
  });
  const resetOnly = formatSubscriptionUsageReset(
    nextResetAt ?? null,
    dateFormat,
    numberFormat,
  );
  const resetText =
    resetOnly &&
    ("fallbackText" in resetOnly
      ? resetOnly.fallbackText
      : resetOnly.absoluteResetText);
  return (
    <TooltipContent side="right" sideOffset={10} className="text-sm">
      <div className="space-y-2">
        {windows.length === 0
          ? (resetText ?? unavailableText)
          : windows.map((item) => {
              const reset = formatSubscriptionUsageReset(
                item.window.resetAt,
                dateFormat,
                numberFormat,
              );
              return (
                <div
                  key={subscriptionUsageDisplayWindowKey(item)}
                  className="space-y-0.5"
                >
                  <div className="flex justify-between gap-4">
                    <span>{windowLabel(item)}</span>
                    <span>{resetHeadlineText(reset, unavailableText)}</span>
                  </div>
                  {reset !== null && !("fallbackText" in reset) && (
                    <p className="text-xs text-on-filled/60">
                      {reset.absoluteText}
                    </p>
                  )}
                </div>
              );
            })}
      </div>
    </TooltipContent>
  );
}

export function AccountCodexResetDialog() {
  const dialog = useGet(accountMenuCodexResetDialog$);
  const setDialog = useSet(setAccountMenuCodexResetDialog$);
  const [reset, confirmReset] = useLoadableSet(
    confirmAccountMenuCodexUsageReset$,
  );
  const viewSignal = useViewSignal();

  return (
    <CodexResetUsageDialog
      open={dialog.open}
      resetCredits={dialog.resetCredits}
      resetting={reset.state === "loading"}
      error={reset.state === "hasError" ? String(reset.error) : null}
      onOpenChange={(open) => {
        setDialog({ ...dialog, open });
      }}
      onConfirm={() => {
        detach(confirmReset(viewSignal), Reason.DomCallback);
      }}
    />
  );
}

function AccountMenuCodexResetControl({
  resetControl,
  resetCredits,
}: {
  readonly resetControl: "menu" | "button";
  readonly resetCredits: number;
}) {
  const { t } = useTranslation();
  // The rows keep the last usage during a refresh. Only the reset action
  // needs to know whether the displayed credits are current.
  const status = useLoadableState(sidebarSubscriptionUsage$);
  const dialog = useGet(accountMenuCodexResetDialog$);
  const openResetDialog = useSet(openSidebarSubscriptionResetDialog$);
  const disabled = dialog.open || status !== "hasData";
  const onReset = () => {
    openResetDialog(resetCredits);
  };
  const resetAction = (
    <>
      <RotateCcw strokeWidth={1.5} />
      {t(($) => {
        return $.settings.models.actions.resetUsage;
      })}
    </>
  );
  return (
    <div className="px-3 pb-3">
      {resetControl === "menu" ? (
        <DropdownMenuItem
          nativeButton
          render={
            <Button
              variant="outline"
              className="w-full justify-center font-normal"
            />
          }
          disabled={disabled}
          onClick={onReset}
        >
          {resetAction}
        </DropdownMenuItem>
      ) : (
        <Button
          variant="outline"
          className="w-full font-normal"
          disabled={disabled}
          onClick={onReset}
        >
          {resetAction}
        </Button>
      )}
    </div>
  );
}

function AccountMenuSubscriptionUsageBar({
  providerLabel,
  windowLabel,
  window,
}: {
  readonly providerLabel: string;
  readonly windowLabel: string;
  readonly window: SubscriptionUsageWindow;
}) {
  const { t } = useTranslation();
  const dateFormat = useGet(zonedDateTimeFormat$);
  const numberFormat = useGet(numberFormat$);
  const percentFormat = useGet(percentFormat$);
  const remainingPercent = subscriptionUsageWindowRemainingPercent(window);
  const displayPercent = formatUsagePercent(remainingPercent, percentFormat);
  let label = t(
    ($) => {
      return $.settings.accountMenu.subscriptions.usageRemaining;
    },
    { provider: providerLabel, window: windowLabel },
  );
  // A meter without aria-valuenow is exposed as zero in Chromium.
  if (remainingPercent === null) {
    const unknown = t(($) => {
      return $.chat.subscriptionReset.unknown;
    });
    label = `${label}: ${unknown}`;
  }
  const tone = usageTone(remainingPercent);
  const reset =
    remainingPercent === 0
      ? formatSubscriptionUsageReset(window.resetAt, dateFormat, numberFormat)
      : null;
  return (
    <div className="flex flex-col gap-1">
      <div className="flex items-center justify-between gap-2">
        <span className="text-muted-foreground">{windowLabel}</span>
        <span className={cn("shrink-0 tabular-nums", tone.textClassName)}>
          {remainingPercent === 0
            ? t(($) => {
                return $.settings.accountMenu.subscriptions.limitReached;
              })
            : displayPercent === null
              ? "—"
              : t(
                  ($) => {
                    return $.settings.models.personal.status.left;
                  },
                  { percent: displayPercent },
                )}
        </span>
      </div>
      <span
        role={remainingPercent === null ? "img" : "meter"}
        aria-label={label}
        aria-valuenow={remainingPercent ?? undefined}
        className="flex h-1 min-w-0 gap-0.5 rounded-full"
      >
        <UsageMeterFill
          remainingPercent={remainingPercent}
          fillClassName={tone.fillClassName}
        />
      </span>
      {remainingPercent === 0 && (
        <span className="text-xs text-muted-foreground">
          {resetHeadlineText(
            reset,
            t(($) => {
              return $.settings.accountMenu.subscriptions.resetTimeUnavailable;
            }),
          )}
        </span>
      )}
    </div>
  );
}

/** Filled usage is blue or amber; exhausted and unknown usage have an empty track. */
function UsageMeterFill({
  remainingPercent,
  fillClassName,
}: {
  readonly remainingPercent: number | null;
  readonly fillClassName: string;
}) {
  if (remainingPercent === null || remainingPercent <= 0) {
    return (
      <span className="block h-full flex-1 rounded-full bg-segment-track" />
    );
  }
  return (
    <>
      <span
        className={cn("block h-full rounded-full", fillClassName)}
        style={{ width: `${String(remainingPercent)}%` }}
      />
      {remainingPercent < 100 && (
        <span className="block h-full min-w-1 flex-1 rounded-full bg-segment-track" />
      )}
    </>
  );
}

function formatUsagePercent(
  value: number | null,
  percentFormat: Intl.NumberFormat,
): string | null {
  if (value === null || !Number.isFinite(value)) {
    return null;
  }
  const rounded = Math.round(value * 10) / 10;
  return percentFormat.format(rounded / 100);
}

/** Status uses restrained color with no persistent animation. */
function usageTone(remainingPercent: number | null): {
  readonly fillClassName: string;
  readonly textClassName: string;
} {
  if (remainingPercent === null) {
    return { fillClassName: "", textClassName: "text-muted-foreground" };
  }
  if (remainingPercent <= 0) {
    return { fillClassName: "", textClassName: "text-foreground" };
  }
  return {
    fillClassName:
      remainingPercent < LOW_REMAINING_PERCENT
        ? "bg-usage-meter-low"
        : "bg-chart-blue-400",
    textClassName: "text-foreground",
  };
}
