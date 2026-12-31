import type {
  ModelProviderResponse,
  PersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  Badge,
  Button,
  cn,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  Popover,
  PopoverContent,
  PopoverTrigger,
  Skeleton,
  surfaceVariants,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { CircleDashed, EllipsisVertical, Plus } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  fallbackSubscriptionUsage,
  formatSubscriptionPlan,
} from "../../../../lib/subscription-usage-windows.ts";
import { now } from "../../../../lib/time.ts";
import {
  monthDayTimeFormat$,
  numberFormat$,
  twoDecimalMaxFormat$,
} from "../../../../signals/locale-formatters.ts";
import {
  antigravitySignInEnabled$,
  openAntigravitySignIn$,
} from "../../../../signals/okou-page/settings/antigravity-device-auth.ts";
import { openClaudeCodeDeviceAuthDialogPersonal$ } from "../../../../signals/okou-page/settings/claude-code-device-auth.ts";
import {
  changeGrokAccount$,
  grokAccounts$,
  openGrokSignIn$,
} from "../../../../signals/okou-page/settings/grok-device-auth.ts";
import { openCodexDeviceAuthDialogPersonal$ } from "../../../../signals/okou-page/settings/codex-device-auth.ts";
import {
  activatePersonalOAuthCredentialAccount$,
  confirmSettingsCodexUsageReset$,
  confirmPersonalAccountDisconnect$,
  personalAccountDisconnectDialog$,
  type SettingsAccount,
  settingsProviders$,
  setPersonalAccountDisconnectDialog$,
  setSettingsCodexResetDialog$,
  settingsCodexResetDialog$,
} from "../../../../signals/okou-page/settings/personal-model-providers.ts";
import {
  PERSONAL_SUBSCRIPTION_PROVIDERS,
  SUBSCRIPTION_PROVIDERS,
} from "../../../../signals/okou-page/subscription-linking.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { SettingsGroupHeading } from "../settings/settings-list.tsx";
import { ConnectorEntryStatus } from "../settings/connector-entry-card.tsx";
import { ProviderIcon } from "../settings/provider-icons.tsx";
import { formatSubscriptionCredits } from "../../subscription-credits-format.ts";
import {
  SubscriptionResetCreditExpiry,
  SubscriptionUsageRings,
  SubscriptionUsageUpdatedAt,
} from "./subscription-usage-rings.tsx";
import {
  CodexResetCreditsButton,
  formatCodexResetCredits,
  CodexResetUsageDialog,
} from "./codex-reset-usage-dialog.tsx";

export function PersonalProvidersTab() {
  return (
    <div className="flex flex-col gap-8">
      <OAuthAccountGroupsSection />
    </div>
  );
}

function PersonalModelsHeading() {
  const { t } = useTranslation();
  return (
    <SettingsGroupHeading
      setting="model-accounts"
      title={t(($) => {
        return $.settings.models.personal.autoTitle;
      })}
      description={t(($) => {
        return $.settings.models.personal.autoDescription;
      })}
    />
  );
}

type PersonalProviderAccountGroup = {
  readonly type: PersonalSubscriptionProviderType;
  readonly title: string;
  readonly canAdd: boolean;
  readonly accounts: readonly SettingsAccount[];
};

function OAuthAccountGroupsSection() {
  const { t } = useTranslation();
  const providersLoadable = useLastLoadable(settingsProviders$);
  const openClaudeCodeDeviceAuthDialog = useSet(
    openClaudeCodeDeviceAuthDialogPersonal$,
  );
  const openCodexDeviceAuthDialog = useSet(openCodexDeviceAuthDialogPersonal$);
  const openAntigravitySignIn = useSet(openAntigravitySignIn$);
  const antigravityEnabled = useLastLoadable(antigravitySignInEnabled$);
  const canAddAntigravity =
    antigravityEnabled.state === "hasData" && antigravityEnabled.data;
  const setDisconnectDialog = useSet(setPersonalAccountDisconnectDialog$);
  const setResetDialog = useSet(setSettingsCodexResetDialog$);
  const pageSignal = useGet(pageSignal$);

  const isLoading = providersLoadable.state === "loading";
  const providers =
    providersLoadable.state === "hasData" ? providersLoadable.data : [];
  const groupTypes: readonly PersonalSubscriptionProviderType[] =
    canAddAntigravity ||
    providers.some((provider) => {
      return provider.type === "antigravity";
    })
      ? PERSONAL_SUBSCRIPTION_PROVIDERS
      : SUBSCRIPTION_PROVIDERS;
  const groupTitles: Readonly<
    Record<PersonalSubscriptionProviderType, string>
  > = {
    "codex-oauth-token": t(($) => {
      return $.settings.models.personal.codexTitle;
    }),
    "claude-code-oauth-token": t(($) => {
      return $.settings.models.personal.claudeTitle;
    }),
    antigravity: t(($) => {
      return $.settings.models.antigravity.title;
    }),
  };
  const accountGroups: readonly PersonalProviderAccountGroup[] = groupTypes.map(
    (type) => {
      const accounts = providers.filter((provider) => {
        return provider.type === type;
      });
      return {
        type,
        title: groupTitles[type],
        canAdd:
          (type !== "antigravity" || canAddAntigravity) &&
          accounts.every((account) => {
            return account.hideAccountIdentity === true;
          }),
        accounts,
      };
    },
  );

  const openAccountAuth = (
    type: PersonalSubscriptionProviderType,
    modelProviderId?: string,
  ) => {
    const args = modelProviderId
      ? { mode: "reconnect" as const, modelProviderId }
      : { mode: "connect" as const };
    if (type === "antigravity") {
      detach(openAntigravitySignIn(args, pageSignal), Reason.DomCallback);
      return;
    }
    const request =
      type === "codex-oauth-token"
        ? openCodexDeviceAuthDialog(args, pageSignal)
        : openClaudeCodeDeviceAuthDialog(args, pageSignal);
    detach(request, Reason.DomCallback);
  };

  if (providersLoadable.state !== "hasData") {
    return (
      <AutoPersonalAccountsReadState
        failed={providersLoadable.state === "hasError"}
      />
    );
  }
  return (
    <section className="flex flex-col gap-3">
      <PersonalModelsHeading />
      <TooltipProvider delay={100}>
        <PersonalProviderAccountsTable
          accountGroups={accountGroups}
          onConnect={openAccountAuth}
          isLoading={isLoading}
          onReconnect={openAccountAuth}
          onDisconnect={(account, fallbackIndex) => {
            setDisconnectDialog({ account, fallbackIndex });
          }}
          onReset={(account) => {
            setResetDialog({
              open: true,
              resetCredits: account.subscriptionResetCredits ?? null,
              accountId: account.id,
            });
          }}
        />
        <GrokAccounts />
      </TooltipProvider>
      <PersonalAccountDisconnectDialogController />
      <CodexResetDialogController />
    </section>
  );
}

function AutoPersonalAccountsReadState({
  failed,
}: {
  readonly failed: boolean;
}) {
  const { t } = useTranslation();
  return (
    <section className="flex flex-col gap-3">
      <PersonalModelsHeading />
      {failed ? (
        <div
          role="alert"
          className={surfaceVariants({
            className: "px-5 py-5 text-sm text-muted-foreground",
          })}
        >
          {t(($) => {
            return $.settings.models.personal.loadError;
          })}
        </div>
      ) : (
        <div
          role="status"
          aria-label={t(($) => {
            return $.settings.models.personal.loadingAccounts;
          })}
          className="flex flex-col gap-3"
        >
          {SUBSCRIPTION_PROVIDERS.map((type) => {
            return (
              <div
                key={type}
                className={surfaceVariants({ className: "@container px-5" })}
              >
                <div className="flex min-h-12 items-center gap-3 pt-3 pb-1">
                  <Skeleton className="size-5 shrink-0" />
                  <Skeleton className="h-4 w-32" />
                </div>
                <OAuthAccountTableRowSkeleton />
              </div>
            );
          })}
        </div>
      )}
    </section>
  );
}

function ConnectPersonalAccountAction({
  count,
  isLoading,
  onAdd,
}: {
  readonly count: number;
  readonly isLoading: boolean;
  readonly onAdd: () => void;
}) {
  const { t } = useTranslation();

  // A narrow card keeps the name and its status on one line each and shows
  // only the plus; the label stays the button's accessible name.
  return (
    <Button
      type="button"
      variant="neutral"
      size="sm"
      className="w-8 gap-1.5 px-0 @[25rem]:w-auto @[25rem]:px-3"
      disabled={isLoading || count >= 10}
      onClick={onAdd}
    >
      <Plus />
      <span className="sr-only @[25rem]:not-sr-only">
        {t(($) => {
          return $.settings.models.personal.connectAccount;
        })}
      </span>
    </Button>
  );
}

function PersonalProviderAccountsTable({
  accountGroups,
  onConnect,
  isLoading,
  onReconnect,
  onDisconnect,
  onReset,
}: {
  readonly accountGroups: readonly PersonalProviderAccountGroup[];
  readonly onConnect: (type: PersonalSubscriptionProviderType) => void;
  readonly isLoading: boolean;
  readonly onReconnect: (
    type: PersonalSubscriptionProviderType,
    modelProviderId: string,
  ) => void;
  readonly onDisconnect: (
    account: ModelProviderResponse,
    fallbackIndex: number,
  ) => void;
  readonly onReset: (account: ModelProviderResponse) => void;
}) {
  return (
    <div className="flex flex-col gap-3">
      {accountGroups.map((group) => {
        return (
          <PersonalProviderAccountTable
            key={group.type}
            group={group}
            onConnect={onConnect}
            isLoading={isLoading}
            onReconnect={onReconnect}
            onDisconnect={onDisconnect}
            onReset={onReset}
          />
        );
      })}
    </div>
  );
}

function GrokAccounts() {
  const { t } = useTranslation();
  const result = useLastLoadable(grokAccounts$);
  const open = useSet(openGrokSignIn$);
  const setDisconnect = useSet(setPersonalAccountDisconnectDialog$);
  const [activation, change] = useLoadableSet(changeGrokAccount$);
  const pageSignal = useGet(pageSignal$);
  if (result.state !== "hasData") {
    return null;
  }
  const { accounts, canAdd } = result.data;
  if (!canAdd && accounts.length === 0) {
    return null;
  }
  const pending = activation.state === "loading";
  return (
    <section
      aria-labelledby="personal-provider-accounts-grok"
      className="@container overflow-hidden rounded-xl border border-surface-border bg-card"
    >
      <div className="flex flex-wrap items-center gap-2 px-3 py-2.5">
        <div className="min-w-0 flex-1">
          <h4
            id="personal-provider-accounts-grok"
            className="text-sm font-medium"
          >
            {t(($) => {
              return $.settings.models.personal.grokTitle;
            })}
          </h4>
          <p className="text-xs text-muted-foreground">
            {t(($) => {
              return $.settings.models.personal.grokPreview;
            })}
          </p>
        </div>
        {canAdd && (
          <ConnectPersonalAccountAction
            count={accounts.length}
            isLoading={pending}
            onAdd={() => {
              detach(open({ mode: "connect" }, pageSignal), Reason.DomCallback);
            }}
          />
        )}
      </div>
      {accounts.map((account, index) => {
        return (
          <div
            key={account.id}
            className="flex items-center gap-2.5 border-t border-border/50 px-4 py-2"
          >
            <OAuthAccountActivateButton
              actionPending={pending}
              detail={null}
              accessibleIdentity={account.label}
              visibleIdentity={account.label}
              isActive={account.isActive}
              onActivate={() => {
                detach(
                  change("activate", account.id, pageSignal),
                  Reason.DomCallback,
                );
              }}
            />
            <span className="min-w-0 flex-1 text-sm wrap-anywhere">
              {account.label}
            </span>
            <OAuthAccountMenu
              actionPending={pending}
              onReconnect={() => {
                detach(
                  open(
                    { mode: "reconnect", modelProviderId: account.id },
                    pageSignal,
                  ),
                  Reason.DomCallback,
                );
              }}
              onDisconnect={() => {
                setDisconnect({
                  account: { ...account, type: "grok" },
                  fallbackIndex: index + 1,
                });
              }}
            />
          </div>
        );
      })}
    </section>
  );
}

const CODEX_RESET_URL = "https://codex-reset.com/";

function PersonalProviderAccountTable({
  group,
  onConnect,
  isLoading,
  onReconnect,
  onDisconnect,
  onReset,
}: {
  readonly group: PersonalProviderAccountGroup;
  readonly onConnect: (type: PersonalSubscriptionProviderType) => void;
  readonly isLoading: boolean;
  readonly onReconnect: (
    type: PersonalSubscriptionProviderType,
    modelProviderId: string,
  ) => void;
  readonly onDisconnect: (
    account: ModelProviderResponse,
    fallbackIndex: number,
  ) => void;
  readonly onReset: (account: ModelProviderResponse) => void;
}) {
  const { t } = useTranslation();
  const headingId = `personal-provider-accounts-${group.type}`;
  const dateFormat = useGet(monthDayTimeFormat$);
  const globalResetAt = group.accounts.find((account) => {
    return account.globalResetAt;
  })?.globalResetAt;
  // A provider without accounts is a single row: the status sits under its
  // name instead of reserving an empty table body.
  const empty = !isLoading && group.accounts.length === 0;

  return (
    <section aria-labelledby={headingId} className="@container">
      <div className={surfaceVariants({ className: "px-5" })}>
        <div
          className={cn(
            "flex items-center gap-3",
            empty ? "py-3.5" : "min-h-12 pt-3 pb-1",
          )}
        >
          <span className="flex size-5 shrink-0 items-center justify-center">
            <ProviderIcon type={group.type} size={20} />
          </span>
          <div className="min-w-0 flex-1">
            <h4
              id={headingId}
              className="text-sm font-medium text-foreground wrap-anywhere"
            >
              {group.title}
            </h4>
            {globalResetAt && (
              <p className="flex flex-wrap items-baseline gap-x-2 text-[13px] text-muted-foreground">
                <span>
                  {t(($) => {
                    return $.settings.models.personal.globalReset;
                  })}
                  {" · "}
                  <time dateTime={globalResetAt}>
                    {dateFormat.format(new Date(globalResetAt))}
                  </time>
                </span>
                <a
                  href={CODEX_RESET_URL}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="underline underline-offset-2"
                >
                  {new URL(CODEX_RESET_URL).hostname}
                </a>
              </p>
            )}
            {empty && (
              <p className="text-[13px] text-muted-foreground">
                {t(($) => {
                  return $.settings.models.personal.noAccounts;
                })}
              </p>
            )}
          </div>
          {group.canAdd && (
            <ConnectPersonalAccountAction
              count={group.accounts.length}
              isLoading={isLoading}
              onAdd={() => {
                onConnect(group.type);
              }}
            />
          )}
        </div>
        {!empty && (
          <div role="table" aria-labelledby={headingId} className="pb-1.5">
            {!isLoading && <AccountColumnHeaders />}
            <div role="rowgroup">
              {isLoading ? (
                <OAuthAccountTableRowSkeleton />
              ) : (
                group.accounts.map((account, index) => {
                  return (
                    <OAuthAccountTableRow
                      key={account.id}
                      account={account}
                      fallbackIndex={index + 1}
                      onReconnect={() => {
                        onReconnect(group.type, account.id);
                      }}
                      onDisconnect={() => {
                        onDisconnect(account, index + 1);
                      }}
                      onReset={() => {
                        onReset(account);
                      }}
                    />
                  );
                })
              )}
            </div>
          </div>
        )}
      </div>
    </section>
  );
}

// The active mark sits in the same 20px slot as the provider's logo, so every
// account name starts on the provider's own text line.
const ACCOUNT_GRID =
  "grid grid-cols-[minmax(0,1fr)_auto] items-center gap-x-2 gap-y-1 @2xl:grid-cols-[minmax(0,1fr)_4.5rem_11rem_7.5rem_2rem]";
const PERSONAL_ACCOUNT_ROW_CLASS = cn(
  ACCOUNT_GRID,
  "relative py-3 before:pointer-events-none before:absolute before:top-0 before:right-0 before:left-8 before:border-t before:border-t-divider",
);
const ACCOUNT_IDENTITY_CLASS = "flex min-h-10 min-w-0 items-center gap-3";
const ACCOUNT_DETAILS_CLASS =
  "col-span-full grid min-w-0 grid-cols-[3.5rem_minmax(0,1fr)_auto] items-center gap-2 pl-8 @max-2xs:grid-cols-[3.5rem_minmax(0,1fr)] @2xl:contents";
const ACCOUNT_MENU_CLASS =
  "col-start-2 row-start-1 -mr-2 flex min-h-10 items-center justify-end @2xl:col-start-5";

function AccountColumnHeaders() {
  const { t } = useTranslation();
  return (
    <div
      role="row"
      className={cn(
        ACCOUNT_GRID,
        "h-8 text-xs text-muted-foreground wrap-anywhere @max-2xl:hidden",
      )}
    >
      <span role="columnheader" className="pl-8">
        {t(($) => {
          return $.settings.models.personal.columns.account;
        })}
      </span>
      <span role="columnheader">
        {t(($) => {
          return $.settings.models.personal.columns.plan;
        })}
      </span>
      <span role="columnheader">
        {t(($) => {
          return $.settings.models.personal.columns.remaining;
        })}
      </span>
      <span role="columnheader">
        {t(($) => {
          return $.settings.models.personal.columns.resets;
        })}
      </span>
      <span role="columnheader" className="sr-only">
        {t(($) => {
          return $.settings.shared.moreOptions;
        })}
      </span>
    </div>
  );
}

const STALE_USAGE_MS = 24 * 60 * 60 * 1000;

function nonBlank(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  return trimmed || null;
}

function personalProviderTitle(
  type: ModelProviderResponse["type"],
  t: ReturnType<typeof useTranslation>["t"],
): string {
  switch (type) {
    case "codex-oauth-token": {
      return t(($) => {
        return $.settings.models.personal.codexTitle;
      });
    }
    case "claude-code-oauth-token": {
      return t(($) => {
        return $.settings.models.personal.claudeTitle;
      });
    }
    case "antigravity": {
      return t(($) => {
        return $.settings.models.antigravity.title;
      });
    }
    default: {
      return t(($) => {
        return $.settings.models.personal.disconnectAccount;
      });
    }
  }
}

function OAuthAccountTableRow({
  account,
  fallbackIndex,
  onReconnect,
  onDisconnect,
  onReset,
}: {
  readonly account: SettingsAccount;
  readonly fallbackIndex: number;
  readonly onReconnect: () => void;
  readonly onDisconnect: () => void;
  readonly onReset: () => void;
}) {
  const { t } = useTranslation();
  const [activation, activate] = useLoadableSet(
    activatePersonalOAuthCredentialAccount$,
  );
  const pageSignal = useGet(pageSignal$);
  const actionPending = activation.state === "loading";
  const onActivate = () => {
    detach(activate(account.id, pageSignal), Reason.DomCallback);
  };
  const usage = fallbackSubscriptionUsage(account);
  const hasUsage = !account.needsReconnect && usage !== null;
  const visibleEmail = nonBlank(account.accountEmail);
  const visibleWorkspace = nonBlank(account.workspaceName);
  const visibleIdentity = visibleEmail ?? visibleWorkspace;
  const accessibleIdentity =
    visibleIdentity ??
    t(
      ($) => {
        return $.settings.models.personal.accountFallback;
      },
      { number: fallbackIndex },
    );
  const plan = formatSubscriptionPlan(account);
  const detail =
    visibleIdentity === null || visibleWorkspace === visibleIdentity
      ? null
      : visibleWorkspace;

  return (
    <div
      role="row"
      data-testid={`oauth-account-${account.id}`}
      className={PERSONAL_ACCOUNT_ROW_CLASS}
    >
      <div role="cell" className={ACCOUNT_IDENTITY_CLASS}>
        <OAuthAccountActivateButton
          actionPending={actionPending}
          detail={detail}
          accessibleIdentity={accessibleIdentity}
          visibleIdentity={visibleIdentity}
          isActive={account.isActive ?? false}
          onActivate={onActivate}
        />
        <OAuthAccountIdentity
          account={account}
          detail={detail}
          identity={visibleIdentity}
          updatedAt={
            hasUsage && !account.globalResetAt
              ? account.subscriptionUsageCachedAt
              : null
          }
        />
      </div>
      <div className={ACCOUNT_DETAILS_CLASS}>
        <div role="cell" className="min-w-0 max-w-full wrap-anywhere">
          {plan ? (
            <Badge className="max-w-full text-[11px] font-normal whitespace-normal text-muted-foreground">
              {plan}
            </Badge>
          ) : (
            <span className="text-xs text-muted-foreground">—</span>
          )}
        </div>
        <div role="cell" className="min-w-0 max-w-full">
          {account.needsReconnect ? (
            <Button
              variant="neutral"
              size="sm"
              className="h-auto min-h-8 max-w-full whitespace-normal wrap-anywhere"
              disabled={actionPending}
              onClick={onReconnect}
            >
              {t(($) => {
                return $.settings.models.personal.reconnectAccount;
              })}
            </Button>
          ) : hasUsage ? (
            <SubscriptionUsageRings
              identity={accessibleIdentity}
              usage={usage}
              inlinePercent
              className="ml-0 min-w-0 flex-wrap justify-start"
              details={<AccountUsageDetails account={account} />}
            />
          ) : (
            <MissingAccountUsage account={account} />
          )}
        </div>
        <div
          role="cell"
          className="min-w-0 empty:hidden @max-2xs:col-span-full @max-2xs:justify-self-end @2xs:w-25 @2xl:w-auto @2xl:empty:block"
        >
          <OAuthAccountResetControl
            account={account}
            resetPending={actionPending}
            onReset={onReset}
          />
        </div>
      </div>
      <div role="cell" className={ACCOUNT_MENU_CLASS}>
        <OAuthAccountMenu
          actionPending={actionPending}
          onReconnect={onReconnect}
          onDisconnect={onDisconnect}
        />
      </div>
    </div>
  );
}

function MissingAccountUsage({
  account,
}: {
  readonly account: ModelProviderResponse;
}) {
  const { t } = useTranslation();
  if (
    account.type !== "codex-oauth-token" ||
    account.subscriptionUsageCachedAt ||
    account.subscriptionNextResetAt ||
    account.subscriptionResetPeriod ||
    account.lastRefreshErrorCode
  ) {
    return <span className="text-xs text-muted-foreground">—</span>;
  }
  const unknown = t(($) => {
    return $.chat.subscriptionReset.unknown;
  });
  const hint = t(($) => {
    return $.settings.models.personal.usageUpdatesOnUse;
  });
  return (
    <Popover>
      <PopoverTrigger
        openOnHover
        delay={240}
        closeDelay={180}
        render={
          <Button
            variant="quiet"
            size="sm"
            aria-description={hint}
            className="max-w-full gap-1 rounded-lg py-0 pr-1 pl-0 text-xs font-medium whitespace-normal [&_svg]:size-7"
          />
        }
      >
        <span
          aria-hidden="true"
          className="relative flex size-7 shrink-0 items-center justify-center font-semibold"
        >
          <CircleDashed
            className="absolute inset-0 opacity-60"
            strokeWidth={1.5}
          />
          ?
        </span>
        <span>{unknown}</span>
      </PopoverTrigger>
      <PopoverContent
        aria-label={unknown}
        side="top"
        className="w-fit max-w-[var(--available-width)] rounded-lg px-3 py-2 text-xs wrap-anywhere"
      >
        {hint}
      </PopoverContent>
    </Popover>
  );
}

function AccountUsageDetails({
  account,
}: {
  readonly account: SettingsAccount;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  return (
    <div className="space-y-1 border-t border-t-divider pt-2 empty:hidden">
      {account.globalResetAt && (
        <p className="text-xs text-muted-foreground">
          {t(($) => {
            return $.settings.models.personal.estimatedUsage;
          })}
        </p>
      )}
      <SubscriptionUsageUpdatedAt
        timestamp={account.subscriptionUsageCachedAt}
      />
      {account.type === "codex-oauth-token" &&
      account.subscriptionResetCredits ? (
        <div className="text-xs text-muted-foreground">
          {formatCodexResetCredits(
            account.subscriptionResetCredits,
            numberFormat,
          )}
        </div>
      ) : null}
      <SubscriptionResetCreditExpiry account={account} />
    </div>
  );
}

function OAuthAccountResetControl({
  account,
  resetPending,
  onReset,
}: {
  readonly account: ModelProviderResponse;
  readonly resetPending: boolean;
  readonly onReset: () => void;
}) {
  if (
    account.type !== "codex-oauth-token" ||
    account.subscriptionResetCredits === undefined ||
    account.subscriptionResetCredits === 0
  ) {
    return null;
  }
  return (
    <CodexResetCreditsButton
      resetCredits={account.subscriptionResetCredits}
      resetCreditsNextExpiresAt={account.subscriptionResetCreditsNextExpiresAt}
      resetPending={resetPending}
      onReset={onReset}
    />
  );
}

// Activating an account is a server-side switch, so it stays an explicit
// command: a button that reports the confirmed account with `aria-pressed`,
// never a radio whose arrow keys would change the account while browsing.
function OAuthAccountActivateButton({
  actionPending,
  detail,
  accessibleIdentity,
  visibleIdentity,
  isActive,
  onActivate,
}: {
  readonly actionPending: boolean;
  readonly detail: string | null | undefined;
  readonly accessibleIdentity: string;
  readonly visibleIdentity: string | null;
  readonly isActive: boolean;
  readonly onActivate: () => void;
}) {
  const { t } = useTranslation();
  const action = isActive
    ? t(($) => {
        return $.settings.models.personal.activeAccount;
      })
    : t(($) => {
        return $.settings.models.personal.useAccount;
      });
  const accessibleLabel = `${action}: ${accessibleIdentity}${detail ? ` (${detail})` : ""}`;
  const tooltipLabel = visibleIdentity
    ? `${action}: ${visibleIdentity}${detail ? ` (${detail})` : ""}`
    : action;

  return (
    <Tooltip>
      <TooltipTrigger
        render={
          <Button
            type="button"
            variant="quiet"
            size="icon-2xs"
            className={cn(
              "mx-0.5 flex h-4 w-4 shrink-0 items-center justify-center rounded-full border border-border bg-input transition-colors hover:border-foreground/40 hover:bg-input disabled:cursor-default disabled:opacity-100",
              isActive && "border-primary bg-primary hover:bg-primary",
            )}
            aria-label={accessibleLabel}
            aria-pressed={isActive}
            disabled={isActive || actionPending}
            onClick={onActivate}
          >
            {isActive ? (
              <span className="h-1.5 w-1.5 rounded-full bg-[hsl(var(--on-filled))]" />
            ) : null}
          </Button>
        }
      />
      <TooltipContent side="top" sideOffset={6}>
        {tooltipLabel}
      </TooltipContent>
    </Tooltip>
  );
}

function OAuthAccountIdentity({
  account,
  detail,
  identity,
  updatedAt,
}: {
  readonly updatedAt: string | null | undefined;
  readonly account: ModelProviderResponse;
  readonly detail: string | null | undefined;
  readonly identity: string | null;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const twoDecimalMaxFormat = useGet(twoDecimalMaxFormat$);
  const statusLabel = account.needsReconnect
    ? t(($) => {
        return $.settings.models.personal.status.stale;
      })
    : t(($) => {
        return $.settings.models.personal.status.connected;
      });
  const credits = account.subscriptionCredits;
  const creditBalance =
    !account.needsReconnect &&
    credits &&
    (credits.unlimited || credits.balance !== null)
      ? formatSubscriptionCredits(account, {
          number: numberFormat,
          twoDecimalMax: twoDecimalMaxFormat,
        })
      : null;

  return (
    <div className="min-w-0">
      {identity ? (
        detail ? (
          <Tooltip>
            <TooltipTrigger
              render={
                <span
                  tabIndex={0}
                  className="block min-w-0 truncate rounded-md px-1 py-0.5 -mx-1 -my-0.5 text-sm font-medium text-foreground outline-none transition-colors hover:bg-state-hover focus-visible:bg-state-hover"
                >
                  {identity}
                </span>
              }
            />
            <TooltipContent side="bottom" align="start" sideOffset={8}>
              {detail}
            </TooltipContent>
          </Tooltip>
        ) : (
          <span className="block min-w-0 truncate text-sm font-medium text-foreground">
            {identity}
          </span>
        )
      ) : null}
      <div
        className={cn(
          "flex min-w-0 flex-wrap items-center gap-1 text-[13px] text-muted-foreground wrap-anywhere @3xs:[&_time]:before:mr-1 @3xs:[&_time]:before:content-['·']",
          identity && "mt-0.5",
        )}
      >
        <ConnectorEntryStatus
          label={
            creditBalance === null
              ? statusLabel
              : `${statusLabel} · ${creditBalance.text}`
          }
          tone={account.needsReconnect ? "warning" : "success"}
          className="text-pretty @max-2xl:gap-1 [&>span]:whitespace-normal"
        />
        {updatedAt && now() - Date.parse(updatedAt) >= STALE_USAGE_MS && (
          <SubscriptionUsageUpdatedAt compact timestamp={updatedAt} />
        )}
      </div>
    </div>
  );
}

function OAuthAccountTableRowSkeleton() {
  return (
    <div
      role="row"
      data-testid="oauth-account-table-skeleton"
      className={PERSONAL_ACCOUNT_ROW_CLASS}
    >
      <div role="cell" className={ACCOUNT_IDENTITY_CLASS}>
        <span className="flex size-5 shrink-0 items-center justify-center">
          <Skeleton className="size-4 rounded-full" />
        </span>
        <div className="min-w-0">
          <Skeleton className="h-4 w-36 max-w-full rounded" />
          <Skeleton className="mt-1.5 h-3 w-20 max-w-full rounded" />
        </div>
      </div>
      <div className={ACCOUNT_DETAILS_CLASS}>
        <div role="cell">
          <Skeleton className="h-5 w-12 rounded" />
        </div>
        <div role="cell" className="flex items-center gap-1.5">
          <Skeleton className="h-7 w-7 rounded-full" />
          <Skeleton className="h-7 w-7 rounded-full" />
        </div>
      </div>
      <div role="cell" className={ACCOUNT_MENU_CLASS}>
        <Skeleton className="h-8 w-8" />
      </div>
    </div>
  );
}

function OAuthAccountMenu({
  actionPending,
  onReconnect,
  onDisconnect,
}: {
  readonly actionPending: boolean;
  readonly onReconnect: () => void;
  readonly onDisconnect: () => void;
}) {
  const { t } = useTranslation();
  const menuItems = [
    {
      label: t(($) => {
        return $.settings.models.personal.reconnectAccount;
      }),
      disabled: actionPending,
      onSelect: onReconnect,
    },
    {
      label: t(($) => {
        return $.settings.models.personal.disconnectAccount;
      }),
      disabled: actionPending,
      onSelect: onDisconnect,
    },
  ];

  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            variant="quiet"
            size="icon-sm"
            showTooltip
            className="shrink-0"
            aria-label={t(($) => {
              return $.settings.shared.moreOptions;
            })}
          />
        }
      >
        <EllipsisVertical />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-44">
        {menuItems.map((item) => {
          return (
            <DropdownMenuItem
              key={item.label}
              disabled={item.disabled}
              onClick={item.onSelect}
            >
              {item.label}
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function PersonalAccountDisconnectDialogController() {
  const { t } = useTranslation();
  const dialog = useGet(personalAccountDisconnectDialog$);
  const setDialog = useSet(setPersonalAccountDisconnectDialog$);
  const [operation, disconnectAccount] = useLoadableSet(
    confirmPersonalAccountDisconnect$,
  );
  const actionPending = operation.state === "loading";
  const pageSignal = useGet(pageSignal$);

  if (!dialog) {
    return null;
  }

  const identity =
    dialog.account.type === "grok"
      ? dialog.account.label
      : (nonBlank(dialog.account.accountEmail) ??
        nonBlank(dialog.account.workspaceName) ??
        personalProviderTitle(dialog.account.type, t));

  const confirmDisconnect = () => {
    detach(disconnectAccount(pageSignal), Reason.DomCallback);
  };

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open && !actionPending) {
          setDialog(null);
        }
      }}
    >
      <DialogContent
        maxWidth="md"
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
      >
        <DialogHeader>
          <DialogTitle className="line-clamp-2 break-words pr-8 leading-snug">
            {t(
              ($) => {
                return $.settings.models.personal.disconnectTitle;
              },
              { account: identity },
            )}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.settings.models.personal.disconnectDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <Button
            type="button"
            variant="outline"
            disabled={actionPending}
            onClick={() => {
              setDialog(null);
            }}
          >
            {t(($) => {
              return $.settings.shared.cancel;
            })}
          </Button>
          <Button
            type="button"
            variant="destructive"
            disabled={actionPending}
            onClick={confirmDisconnect}
          >
            {actionPending
              ? t(($) => {
                  return $.settings.models.personal.disconnecting;
                })
              : t(($) => {
                  return $.settings.models.personal.disconnectAccount;
                })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function CodexResetDialogController() {
  const resetDialog = useGet(settingsCodexResetDialog$);
  const setResetDialog = useSet(setSettingsCodexResetDialog$);
  const [resetLoadable, confirmReset] = useLoadableSet(
    confirmSettingsCodexUsageReset$,
  );
  const pageSignal = useGet(pageSignal$);

  const handleConfirmReset = () => {
    detach(confirmReset(pageSignal), Reason.DomCallback);
  };

  return (
    <CodexResetUsageDialog
      open={resetDialog.open}
      resetCredits={resetDialog.resetCredits}
      resetting={resetLoadable.state === "loading"}
      error={
        resetLoadable.state === "hasError" ? String(resetLoadable.error) : null
      }
      onOpenChange={(open) => {
        setResetDialog({
          ...resetDialog,
          open,
        });
      }}
      onConfirm={handleConfirmReset}
    />
  );
}
