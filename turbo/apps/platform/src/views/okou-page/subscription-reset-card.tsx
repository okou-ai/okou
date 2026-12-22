import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { useLoadableSet } from "ccstate-react/experimental";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import {
  Badge,
  Button,
  Skeleton,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLoadable,
  type Loadable,
} from "ccstate-react";
import { Loader2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import type {
  ResetOutcome,
  SubscriptionResetSignals,
} from "../../signals/chat-page/subscription-reset-block.ts";
import { fallbackSubscriptionUsage } from "../../lib/subscription-usage-windows.ts";
import {
  numberFormat$,
  zonedDateTimeFormat$,
} from "../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatCard } from "./components/chat-card.tsx";
import {
  formatAccountUsageReset,
  SubscriptionUsageRings,
  SubscriptionUsageUpdatedAt,
} from "./components/preferences/subscription-usage-rings.tsx";
import { ConnectorEntryStatus } from "./components/settings/connector-entry-card.tsx";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";
import { formatCodexResetCreditExpiry } from "./subscription-usage-format.ts";

export function SubscriptionResetCard({
  signals,
}: {
  readonly signals: SubscriptionResetSignals;
}) {
  return (
    <div className="@container w-full">
      <ChatCard
        data-testid="subscription-reset-card-shell"
        className="h-[136px] w-full @[640px]:h-[88px]"
      >
        <SubscriptionResetCardContent signals={signals} />
      </ChatCard>
    </div>
  );
}

function resetSupported(account: ModelProviderResponse | null): boolean {
  return (
    account?.type === "codex-oauth-token" &&
    account.subscriptionResetSupported === true
  );
}

function useResetNotice(
  account: ModelProviderResponse | null,
  operation: Loadable<ResetOutcome> | { readonly state: "idle" },
  readFailed: boolean,
  unavailable: boolean,
): string | null {
  const { t } = useTranslation();
  if (readFailed) {
    return t(($) => {
      return $.chat.subscriptionReset.loadFailed;
    });
  }
  if (unavailable) {
    return t(($) => {
      return $.chat.subscriptionReset.unavailable;
    });
  }
  if (!account) {
    return t(($) => {
      return $.chat.subscriptionReset.loading;
    });
  }
  if (!resetSupported(account)) {
    return t(($) => {
      return $.chat.subscriptionReset.unsupported;
    });
  }
  if (account.needsReconnect) {
    return t(($) => {
      return $.chat.subscriptionReset.reconnect;
    });
  }
  if (operation.state === "hasError") {
    return t(($) => {
      return $.chat.subscriptionReset.error;
    });
  }
  if (operation.state === "loading") {
    return t(($) => {
      return $.chat.subscriptionReset.resetting;
    });
  }
  const outcome = operation.state === "hasData" ? operation.data : undefined;
  switch (outcome) {
    case "reset": {
      return t(($) => {
        return $.chat.subscriptionReset.reset;
      });
    }
    case "nothingToReset": {
      return t(($) => {
        return $.chat.subscriptionReset.nothingToReset;
      });
    }
    case "noCredit": {
      return t(($) => {
        return $.chat.subscriptionReset.noCredit;
      });
    }
    case "alreadyRedeemed": {
      return t(($) => {
        return $.chat.subscriptionReset.alreadyRedeemed;
      });
    }
    case undefined: {
      return account.subscriptionResetCredits === 0
        ? t(($) => {
            return $.chat.subscriptionReset.noCredit;
          })
        : null;
    }
  }
}

function SubscriptionResetCardContent({
  signals,
}: {
  readonly signals: SubscriptionResetSignals;
}) {
  const loadable = useLoadable(signals.status$);
  const last = useLastLoadable(signals.status$);
  const [operation, confirm] = useLoadableSet(signals.confirm$);
  const pageSignal = useGet(pageSignal$);
  const status =
    loadable.state === "hasData"
      ? loadable.data
      : last.state === "hasData"
        ? last.data
        : null;
  const account = status?.kind === "ready" ? status.account : null;
  const refreshing = loadable.state === "loading";
  const readFailed = loadable.state === "hasError";
  const notice = useResetNotice(
    account,
    operation,
    readFailed,
    status?.kind === "unavailable",
  );
  return (
    <TooltipProvider delay={100}>
      <div
        data-testid="subscription-reset-card"
        aria-busy={refreshing || operation.state === "loading"}
        className="flex h-full w-full flex-col justify-between gap-3 p-3 text-left @[640px]:flex-row @[640px]:items-center"
      >
        <SubscriptionResetIdentity
          account={account}
          notice={notice}
          loading={refreshing && !account}
        />
        <SubscriptionResetControls
          account={account}
          pending={operation.state === "loading"}
          disabled={resetActionDisabled(
            account,
            operation,
            refreshing || readFailed,
          )}
          onConfirm={() => {
            detach(confirm(pageSignal), Reason.DomCallback);
          }}
          notice={notice}
        />
      </div>
    </TooltipProvider>
  );
}

function SubscriptionResetIdentity({
  account,
  notice,
  loading,
}: {
  readonly account: ModelProviderResponse | null;
  readonly notice: string | null;
  readonly loading: boolean;
}) {
  const { t } = useTranslation();
  const labels = useResetIdentity(account);
  return (
    <SubscriptionResetIdentityContent
      account={account}
      notice={notice}
      loading={loading}
      labels={labels}
      connected={t(($) => {
        return $.settings.models.personal.status.connected;
      })}
    />
  );
}

function subscriptionResetProvider(
  type: ModelProviderResponse["type"] | undefined,
): string {
  switch (type) {
    case "codex-oauth-token": {
      return "Codex";
    }
    case "antigravity": {
      return "Google AI";
    }
    default: {
      return "Claude Code";
    }
  }
}

function nonBlank(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  return trimmed || null;
}

function useResetIdentity(account: ModelProviderResponse | null) {
  const { t } = useTranslation();
  const resetDateFormat = useGet(zonedDateTimeFormat$);
  const numberFormat = useGet(numberFormat$);
  const provider = subscriptionResetProvider(account?.type);
  const identity =
    nonBlank(account?.accountEmail) ?? nonBlank(account?.workspaceName);
  const plan = nonBlank(account?.planType);
  const title = account
    ? identity
      ? t(
          ($) => {
            return $.chat.subscriptionReset.account;
          },
          {
            provider,
            account: identity,
            plan:
              plan ??
              t(($) => {
                return $.chat.subscriptionReset.unknown;
              }),
          },
        )
      : plan
        ? `${provider} · ${plan}`
        : provider
    : t(($) => {
        return $.chat.subscriptionReset.title;
      });
  const reset = account
    ? formatAccountUsageReset(account, resetDateFormat, numberFormat)
    : null;
  const recovery = reset && "tooltipTitle" in reset ? reset.tooltipTitle : null;
  const absolute =
    reset && "absoluteText" in reset ? reset.absoluteText : undefined;
  return { provider, identity, plan, title, recovery, absolute };
}

function SubscriptionResetIdentityContent({
  account,
  notice,
  loading,
  labels: { provider, identity, plan, title, recovery, absolute },
  connected,
}: {
  readonly account: ModelProviderResponse | null;
  readonly notice: string | null;
  readonly loading: boolean;
  readonly labels: ReturnType<typeof useResetIdentity>;
  readonly connected: string;
}) {
  return (
    <div className="flex min-w-0 items-center gap-3">
      <div className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-gray-50">
        {account ? (
          <ProviderIcon type={account.type} size={22} />
        ) : (
          <Skeleton className="size-5 rounded-md" />
        )}
      </div>
      <div className="min-w-0">
        <div className="flex h-5 min-w-0 items-center gap-2 text-sm font-medium">
          {loading ? (
            <Skeleton className="h-3 w-40 max-w-full" />
          ) : (
            <span className="min-w-0 truncate">
              {account
                ? identity
                  ? `${provider} · ${identity}`
                  : provider
                : title}
            </span>
          )}
          {plan ? (
            <Badge className="shrink-0 text-[11px] font-normal text-muted-foreground">
              {plan.charAt(0).toUpperCase() + plan.slice(1)}
            </Badge>
          ) : null}
        </div>
        <div className="mt-0.5 flex h-5 min-w-0 items-center gap-1 text-xs leading-5 text-muted-foreground">
          {loading ? (
            <LoadingSkeleton variant="text" label={notice ?? title} />
          ) : notice ? (
            <Tooltip>
              <TooltipTrigger
                render={
                  <div role="status" className="min-w-0 truncate">
                    {notice}
                  </div>
                }
              />
              <TooltipContent>{notice}</TooltipContent>
            </Tooltip>
          ) : (
            <>
              <ConnectorEntryStatus
                label={connected}
                tone="success"
                className="shrink-0 gap-1 text-xs"
              />
              {recovery ? (
                <span aria-description={absolute} className="min-w-0 truncate">
                  · {recovery}
                </span>
              ) : null}
            </>
          )}
        </div>
      </div>
    </div>
  );
}

function resetActionDisabled(
  account: ModelProviderResponse | null,
  operation: Loadable<ResetOutcome> | { readonly state: "idle" },
  readUnavailable: boolean,
): boolean {
  const terminal = operation.state !== "idle";
  const credits = account?.subscriptionResetCredits;
  return (
    terminal ||
    readUnavailable ||
    account?.needsReconnect === true ||
    !(credits && credits > 0)
  );
}

function useResetCreditLabel(account: ModelProviderResponse | null): string {
  const { t } = useTranslation();
  const credits = account?.subscriptionResetCredits;
  return credits === null || credits === undefined
    ? t(($) => {
        return $.chat.subscriptionReset.creditsUnknown;
      })
    : t(
        ($) => {
          return $.chat.subscriptionReset.credits;
        },
        { count: credits },
      );
}

function SubscriptionResetDetails({
  account,
  notice,
}: {
  readonly account: ModelProviderResponse;
  readonly notice: string | null;
}) {
  const { t } = useTranslation();
  const credits = useResetCreditLabel(account);
  const dateFormat = useGet(zonedDateTimeFormat$);
  const numberFormat = useGet(numberFormat$);
  const expiry =
    resetSupported(account) && (account.subscriptionResetCredits ?? 0) > 0
      ? formatCodexResetCreditExpiry(
          account.subscriptionResetCreditsNextExpiresAt,
          numberFormat,
        )
      : null;
  const identity =
    nonBlank(account.accountEmail) ?? nonBlank(account.workspaceName);
  return (
    <div className="space-y-2 border-t border-border pt-3 text-xs leading-5">
      {identity ? (
        <div className="break-all font-medium">{identity}</div>
      ) : null}
      <SubscriptionUsageUpdatedAt
        timestamp={account.subscriptionUsageCachedAt}
      />
      {resetSupported(account) ? <div>{credits}</div> : null}
      {expiry ? (
        <div className="text-muted-foreground">
          {t(
            ($) => {
              return $.chat.subscriptionReset.expiresAt;
            },
            { time: dateFormat.format(expiry.date) },
          )}
        </div>
      ) : null}
      {notice ? <div role="status">{notice}</div> : null}
      {resetSupported(account) ? (
        <div className="text-muted-foreground">
          {t(($) => {
            return $.chat.subscriptionReset.confirmation;
          })}
        </div>
      ) : null}
    </div>
  );
}

function SubscriptionResetControls({
  account,
  pending,
  disabled,
  onConfirm,
  notice,
}: {
  readonly account: ModelProviderResponse | null;
  readonly pending: boolean;
  readonly disabled: boolean;
  readonly onConfirm: () => void;
  readonly notice: string | null;
}) {
  const { t } = useTranslation();
  const creditLabel = useResetCreditLabel(account);
  const credits = account?.subscriptionResetCredits;
  const label = pending
    ? t(($) => {
        return $.chat.subscriptionReset.resetting;
      })
    : credits === null || credits === undefined
      ? t(($) => {
          return $.chat.subscriptionReset.confirmUnknown;
        })
      : t(
          ($) => {
            return $.chat.subscriptionReset.confirm;
          },
          { count: credits },
        );
  return (
    <div className="flex h-9 w-full shrink-0 items-center justify-between gap-3 @[640px]:w-auto @[640px]:justify-end">
      <div className="flex min-w-16 shrink-0 items-center">
        {account ? (
          <SubscriptionUsageRings
            identity={
              nonBlank(account.accountEmail) ??
              nonBlank(account.workspaceName) ??
              subscriptionResetProvider(account.type)
            }
            usage={fallbackSubscriptionUsage(account)}
            className="ml-0"
            showUnknown
            details={
              <SubscriptionResetDetails account={account} notice={notice} />
            }
          />
        ) : (
          <div className="flex items-center gap-1.5" aria-hidden>
            <Skeleton className="size-7 rounded-full" />
            <Skeleton className="size-7 rounded-full" />
          </div>
        )}
      </div>
      <div className="flex h-9 shrink-0 items-center gap-2">
        {resetSupported(account) ? (
          <span className="sr-only">
            <span>{creditLabel}</span>
            <span>
              {t(($) => {
                return $.chat.subscriptionReset.confirmation;
              })}
            </span>
          </span>
        ) : null}
        <div className="flex h-9 min-w-24 shrink-0 justify-end">
          {resetSupported(account) ? (
            <Button
              size="sm"
              aria-label={label}
              aria-description={`${creditLabel} ${t(($) => {
                return $.chat.subscriptionReset.confirmation;
              })}`}
              disabled={disabled}
              className="h-9 min-w-24 shrink-0 gap-1.5"
              onClick={onConfirm}
            >
              {pending ? <Loader2 size={14} className="animate-spin" /> : null}
              <span>{label}</span>
            </Button>
          ) : null}
        </div>
      </div>
    </div>
  );
}
