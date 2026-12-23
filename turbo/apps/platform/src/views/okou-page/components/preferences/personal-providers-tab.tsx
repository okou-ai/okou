import type { ReactNode } from "react";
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
  DialogTrigger,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  IconButton,
  surfaceVariants,
  Skeleton,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Check, Clock3, Ellipsis, Plus } from "lucide-react";
import { useTranslation } from "react-i18next";
import { formatSubscriptionPlan } from "../../../../lib/subscription-usage-windows.ts";
import {
  numberFormat$,
  twoDecimalMaxFormat$,
} from "../../../../signals/locale-formatters.ts";
import {
  antigravitySignInEnabled$,
  openAntigravitySignIn$,
} from "../../../../signals/okou-page/settings/antigravity-device-auth.ts";
import { openClaudeCodeDeviceAuthDialogPersonal$ } from "../../../../signals/okou-page/settings/claude-code-device-auth.ts";
import { openCodexDeviceAuthDialogPersonal$ } from "../../../../signals/okou-page/settings/codex-device-auth.ts";
import {
  activatePersonalOAuthCredentialAccount$,
  confirmSettingsCodexUsageReset$,
  confirmPersonalAccountDisconnect$,
  personalAccountDisconnectDialog$,
  personalConfiguredProviders$,
  personalAccountSort$,
  setPersonalAccountSort$,
  type PersonalAccountSort,
  setPersonalAccountDisconnectDialog$,
  setSettingsCodexResetDialog$,
  settingsCodexResetDialog$,
} from "../../../../signals/okou-page/settings/personal-model-providers.ts";
import { SUBSCRIPTION_PROVIDERS } from "../../../../signals/okou-page/subscription-linking.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { ConnectorEntryStatus } from "../settings/connector-entry-card.tsx";
import { ProviderIcon } from "../settings/provider-icons.tsx";
import { formatSubscriptionCredits } from "../../subscription-credits-format.ts";
import {
  SubscriptionResetCreditExpiry,
  SubscriptionUsageIndicator,
  SubscriptionUsageMeter,
  SubscriptionUsageUpdatedAt,
  SubscriptionUsageWindowDetails,
} from "./subscription-usage-rings.tsx";
import {
  CodexResetCreditsButton,
  formatCodexResetCredits,
  CodexResetUsageDialog,
} from "./codex-reset-usage-dialog.tsx";

import {
  AccountQuotaHeadings,
  AccountSortMenu,
  personalAccountTable,
  quotaGrid,
  type AccountQuotaColumn,
  type PersonalAccountRow,
} from "./personal-account-quotas.tsx";

const ACCOUNT_LIMIT = 10;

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
    <div className="flex flex-wrap items-start justify-between gap-3">
      <div className="min-w-0 flex-1">
        <h2 className="text-xl font-semibold tracking-tight text-foreground">
          {t(($) => {
            return $.settings.models.personal.autoTitle;
          })}
        </h2>
        <p className="mt-1 text-sm text-muted-foreground">
          {t(($) => {
            return $.settings.models.personal.autoDescription;
          })}
        </p>
      </div>
    </div>
  );
}

type PersonalProviderAccountGroup = {
  readonly type: PersonalSubscriptionProviderType;
  readonly title: string;
  readonly canAdd: boolean;
  readonly accounts: readonly ModelProviderResponse[];
};

function OAuthAccountGroupsSection() {
  const { t } = useTranslation();
  const providersLoadable = useLastLoadable(personalConfiguredProviders$);
  const openClaudeCodeDeviceAuthDialog = useSet(
    openClaudeCodeDeviceAuthDialogPersonal$,
  );
  const openCodexDeviceAuthDialog = useSet(openCodexDeviceAuthDialogPersonal$);
  const openAntigravitySignIn = useSet(openAntigravitySignIn$);
  const antigravityEnabled = useLastLoadable(antigravitySignInEnabled$);
  const canAddAntigravity =
    antigravityEnabled.state === "hasData" && antigravityEnabled.data;
  const setDisconnectDialog = useSet(setPersonalAccountDisconnectDialog$);
  const pageSignal = useGet(pageSignal$);

  const providers =
    providersLoadable.state === "hasData" ? providersLoadable.data : [];
  const groupTypes: readonly PersonalSubscriptionProviderType[] =
    canAddAntigravity ||
    providers.some((provider) => {
      return provider.type === "antigravity";
    })
      ? [...SUBSCRIPTION_PROVIDERS, "antigravity"]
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
      return {
        type,
        title: groupTitles[type],
        canAdd: type !== "antigravity" || canAddAntigravity,
        accounts: providers.filter((provider) => {
          return provider.type === type;
        }),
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
    <section className="flex flex-col gap-4">
      <PersonalModelsHeading />
      <TooltipProvider delay={100}>
        <PersonalProviderAccountsTable
          accountGroups={accountGroups}
          onConnect={openAccountAuth}
          onReconnect={openAccountAuth}
          onDisconnect={(account, fallbackIndex) => {
            setDisconnectDialog({ account, fallbackIndex });
          }}
        />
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
    <section className="flex flex-col gap-6">
      <PersonalModelsHeading />
      {failed ? (
        <div className="flex flex-col items-start gap-4" role="alert">
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return $.settings.models.personal.loadError;
            })}
          </p>
        </div>
      ) : (
        <div
          role="status"
          aria-label={t(($) => {
            return $.settings.models.personal.loadingAccounts;
          })}
          className={surfaceVariants({ className: "@container p-4 @xl:p-6" })}
        >
          <Skeleton className="h-4 w-32" />
          <OAuthAccountTableRowSkeleton grid={ACCOUNT_GRID} />
        </div>
      )}
    </section>
  );
}

function ConnectPersonalAccountAction({
  group,
  onAdd,
}: {
  readonly group: PersonalProviderAccountGroup;
  readonly onAdd: (type: PersonalSubscriptionProviderType) => void;
}) {
  const { t } = useTranslation();

  // A narrow card keeps the name and its status on one line each and shows
  // only the plus; the label stays the button's accessible name.
  return (
    <Button
      type="button"
      variant="neutral"
      size="sm"
      className="h-9 w-9 gap-2 rounded-lg px-0 @[25rem]:w-auto @[25rem]:px-3"
      disabled={group.accounts.length >= ACCOUNT_LIMIT}
      onClick={() => {
        onAdd(group.type);
      }}
    >
      <Plus size={14} />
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
  onReconnect,
  onDisconnect,
}: {
  readonly accountGroups: readonly PersonalProviderAccountGroup[];
  readonly onConnect: (type: PersonalSubscriptionProviderType) => void;
  readonly onReconnect: (
    type: PersonalSubscriptionProviderType,
    modelProviderId: string,
  ) => void;
  readonly onDisconnect: (
    account: ModelProviderResponse,
    fallbackIndex: number,
  ) => void;
}) {
  return (
    <div className="flex flex-col gap-5">
      {accountGroups.map((group) => {
        return (
          <PersonalProviderAccountTable
            key={group.type}
            group={group}
            onConnect={onConnect}
            onReconnect={onReconnect}
            onDisconnect={onDisconnect}
          />
        );
      })}
    </div>
  );
}

function AccountGroupHeader({
  group,
  headingId,
  onConnect,
  sortMenu,
}: {
  readonly group: PersonalProviderAccountGroup;
  readonly headingId: string;
  readonly onConnect: (type: PersonalSubscriptionProviderType) => void;
  readonly sortMenu: ReactNode;
}) {
  const { t } = useTranslation();
  const empty = group.accounts.length === 0;
  return (
    <div className="flex items-center gap-2 py-4 @xl:gap-3 @xl:py-5">
      <span className="shrink-0 @max-3xs:hidden">
        <ProviderIcon type={group.type} size={24} />
      </span>
      <div className="min-w-0 flex-1">
        <div className="flex flex-wrap items-baseline gap-x-3">
          <h4
            id={headingId}
            className="text-base font-semibold tracking-tight text-foreground wrap-anywhere"
          >
            {group.title}
          </h4>
          {!empty && (
            <span className="text-xs tabular-nums text-muted-foreground">
              {group.accounts.length} / {ACCOUNT_LIMIT}
            </span>
          )}
        </div>
        {empty && (
          <p className="mt-0.5 text-xs text-muted-foreground">
            {t(($) => {
              return $.settings.models.personal.noAccounts;
            })}
          </p>
        )}
      </div>
      {sortMenu}
      {group.canAdd && (
        <ConnectPersonalAccountAction group={group} onAdd={onConnect} />
      )}
    </div>
  );
}

function PersonalProviderAccountTable({
  group,
  onConnect,
  onReconnect,
  onDisconnect,
}: {
  readonly group: PersonalProviderAccountGroup;
  readonly onConnect: (type: PersonalSubscriptionProviderType) => void;
  readonly onReconnect: (
    type: PersonalSubscriptionProviderType,
    modelProviderId: string,
  ) => void;
  readonly onDisconnect: (
    account: ModelProviderResponse,
    fallbackIndex: number,
  ) => void;
}) {
  const headingId = `personal-provider-accounts-${group.type}`;
  // A provider without accounts is a single row: the status sits under its
  // name instead of reserving an empty table body.
  const empty = group.accounts.length === 0;

  const sort = useGet(personalAccountSort$)[group.type];
  const setSort = useSet(setPersonalAccountSort$);
  const setResetDialog = useSet(setSettingsCodexResetDialog$);
  const onSort = (next: PersonalAccountSort | undefined) => {
    setSort(group.type, next);
  };
  const { rows, quotas, choices, selected } = personalAccountTable(
    group.accounts,
    sort,
  );
  const codex = group.type === "codex-oauth-token";
  const shared =
    quotas.length > 0 &&
    quotas.length <= 5 &&
    (rows.length >= 4 || quotas.length >= 4);
  const grid = cn(
    ACCOUNT_GRID,
    codex
      ? "@3xl:grid-cols-[32%_5rem_minmax(0,1fr)_6.5rem_2rem]"
      : "@3xl:grid-cols-[32%_5rem_minmax(0,1fr)_2rem]",
  );

  return (
    <section aria-labelledby={headingId} className="@container/provider">
      <div className={surfaceVariants({ className: "px-4 @xl:px-6" })}>
        <AccountGroupHeader
          group={group}
          headingId={headingId}
          onConnect={onConnect}
          sortMenu={
            rows.length > 1 &&
            choices.length > 0 && (
              <AccountSortMenu
                choices={choices}
                selected={selected}
                onSort={onSort}
              />
            )
          }
        />
        {!empty && (
          <div
            role="table"
            aria-labelledby={headingId}
            className="border-t border-t-gray-400"
          >
            <AccountColumnHeaders
              grid={grid}
              shared={shared}
              codex={codex}
              quotas={quotas}
              selected={selected}
              onSort={onSort}
              sortable={rows.length > 1}
            />
            <div role="rowgroup">
              {rows.map((row) => {
                const { account, fallbackIndex } = row;
                const resetCredits = account.subscriptionResetCredits;
                // Null means the count is unknown. Only zero or an absent
                // entitlement removes the Codex reset action.
                const reset =
                  codex && resetCredits !== undefined && resetCredits !== 0
                    ? {
                        credits: resetCredits,
                        open: () => {
                          setResetDialog({
                            open: true,
                            resetCredits,
                            accountId: account.id,
                          });
                        },
                      }
                    : undefined;
                return (
                  <OAuthAccountTableRow
                    key={account.id}
                    row={row}
                    grid={grid}
                    quotas={quotas}
                    shared={shared}
                    onReconnect={() => {
                      onReconnect(group.type, account.id);
                    }}
                    onDisconnect={() => {
                      onDisconnect(account, fallbackIndex);
                    }}
                    reset={reset}
                  />
                );
              })}
            </div>
          </div>
        )}
      </div>
    </section>
  );
}

function AccountColumnHeaders({
  grid,
  shared,
  codex,
  quotas,
  selected,
  onSort,
  sortable,
}: {
  readonly grid: string;
  readonly shared: boolean;
  readonly codex: boolean;
  readonly quotas: readonly AccountQuotaColumn[];
  readonly selected: PersonalAccountSort | undefined;
  readonly onSort: (sort: PersonalAccountSort | undefined) => void;
  readonly sortable: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div
      role="row"
      className={cn(
        grid,
        "pt-3 text-xs text-muted-foreground wrap-anywhere",
        shared ? "@max-3xl:hidden" : "sr-only",
      )}
    >
      <span
        role="columnheader"
        aria-sort={selected?.key === "credits" ? selected.direction : undefined}
      >
        {t(($) => {
          return $.settings.models.personal.columns.account;
        })}
      </span>
      <span role="columnheader">
        {t(($) => {
          return $.settings.models.personal.columns.plan;
        })}
      </span>
      <span
        role="columnheader"
        className="min-w-0"
        aria-sort={
          selected?.key === "credits" ? undefined : selected?.direction
        }
      >
        {shared ? (
          <AccountQuotaHeadings
            quotas={quotas}
            selected={selected}
            onSort={onSort}
            sortable={sortable}
          />
        ) : (
          t(($) => {
            return $.settings.models.personal.columns.remaining;
          })
        )}
      </span>
      {codex && (
        <span role="columnheader">
          {t(($) => {
            return $.settings.models.personal.columns.resets;
          })}
        </span>
      )}
      <span role="columnheader" className="sr-only">
        {t(($) => {
          return $.settings.shared.moreOptions;
        })}
      </span>
    </div>
  );
}

const ACCOUNT_GRID =
  "grid min-w-0 grid-cols-[minmax(0,1fr)_auto_2rem] items-center gap-x-2 gap-y-3 @3xl:gap-x-4";
const ACCOUNT_MENU_CLASS =
  "col-start-3 row-start-1 flex justify-end @3xl:col-start-auto @3xl:row-start-auto";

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
  row,
  grid,
  quotas,
  shared,
  onReconnect,
  onDisconnect,
  reset,
}: {
  readonly row: PersonalAccountRow;
  readonly grid: string;
  readonly quotas: readonly AccountQuotaColumn[];
  readonly shared: boolean;
  readonly onReconnect: () => void;
  readonly onDisconnect: () => void;
  readonly reset:
    { readonly credits: number | null; readonly open: () => void } | undefined;
}) {
  const { t } = useTranslation();
  const { account, fallbackIndex } = row;
  const [activation, activate] = useLoadableSet(
    activatePersonalOAuthCredentialAccount$,
  );
  const pageSignal = useGet(pageSignal$);
  const actionPending = activation.state === "loading";
  const onActivate = () => {
    detach(activate(account.id, pageSignal), Reason.DomCallback);
  };
  const visibleWorkspace = nonBlank(account.workspaceName);
  const visibleIdentity = nonBlank(account.accountEmail) ?? visibleWorkspace;
  const accessibleIdentity =
    visibleIdentity ??
    t(
      ($) => {
        return $.settings.models.personal.accountFallback;
      },
      { number: fallbackIndex },
    );
  const detail = visibleWorkspace === visibleIdentity ? null : visibleWorkspace;
  const canSwitch = !account.needsReconnect && !account.isActive;

  return (
    <div
      role="row"
      data-testid={`oauth-account-${account.id}`}
      className={cn(
        grid,
        "group/account min-h-20 py-4 not-first:border-t not-first:border-t-gray-400",
      )}
    >
      <div role="cell" className="min-w-0">
        <OAuthAccountIdentity
          row={row}
          identity={visibleIdentity}
          detail={detail}
          action={
            !account.needsReconnect && (
              <OAuthAccountActivateButton
                actionPending={actionPending}
                detail={detail}
                accessibleIdentity={accessibleIdentity}
                isActive={account.isActive ?? false}
                onActivate={onActivate}
              />
            )
          }
        />
      </div>
      <AccountPlan account={account} />
      <div role="cell" className="col-span-full min-w-0 @3xl:col-span-1">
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
        ) : (
          <AccountMeters
            row={row}
            identity={accessibleIdentity}
            quotas={quotas}
            shared={shared}
          />
        )}
      </div>
      {account.type === "codex-oauth-token" && (
        <div
          role="cell"
          className="col-span-full min-w-0 empty:hidden @3xl:col-span-1 @3xl:justify-self-center @3xl:empty:block"
        >
          {reset && (
            <CodexResetCreditsButton
              resetCredits={reset.credits}
              resetCreditsNextExpiresAt={
                account.subscriptionResetCreditsNextExpiresAt
              }
              resetPending={actionPending}
              onReset={reset.open}
            />
          )}
        </div>
      )}
      <div role="cell" className={ACCOUNT_MENU_CLASS}>
        <OAuthAccountMenu
          actionPending={actionPending}
          onActivate={canSwitch ? onActivate : undefined}
          onReset={reset?.open}
          onReconnect={onReconnect}
          onDisconnect={onDisconnect}
        />
      </div>
    </div>
  );
}

function AccountPlan({ account }: { readonly account: ModelProviderResponse }) {
  const plan = formatSubscriptionPlan(account);
  return (
    <div role="cell" className="min-w-0 max-w-24 wrap-anywhere">
      {plan ? (
        <Badge className="max-w-full text-xs font-medium whitespace-normal text-muted-foreground">
          {plan}
        </Badge>
      ) : (
        <span className="text-xs text-muted-foreground">—</span>
      )}
    </div>
  );
}

function AccountMeters({
  row,
  identity,
  quotas,
  shared,
}: {
  readonly row: PersonalAccountRow;
  readonly identity: string;
  readonly quotas: readonly AccountQuotaColumn[];
  readonly shared: boolean;
}) {
  const { t } = useTranslation();
  const { account, windows } = row;
  if (!windows.size) {
    return (
      <span className="flex items-center gap-1.5 text-xs text-muted-foreground wrap-anywhere">
        <Clock3 size={14} aria-hidden className="shrink-0" />
        {t(($) => {
          return $.settings.models.personal.waitingForUsage;
        })}
      </span>
    );
  }
  return (
    <div className={quotaGrid(quotas.length)}>
      {quotas.map(({ key, label }) => {
        const item = windows.get(key);
        const caption = (
          <span
            className={cn(
              "text-xs font-normal text-muted-foreground wrap-anywhere",
              shared && "@3xl/provider:hidden",
            )}
          >
            {label}
          </span>
        );
        return item ? (
          <SubscriptionUsageIndicator
            key={key}
            identity={identity}
            item={item}
            meterLabel={caption}
            details={<AccountUsageDetails account={account} />}
          />
        ) : (
          <span key={key} className="min-w-0 pb-1">
            <SubscriptionUsageMeter label={caption} remaining={null} />
          </span>
        );
      })}
    </div>
  );
}

function AccountUsageDetails({
  account,
}: {
  readonly account: ModelProviderResponse;
}) {
  const numberFormat = useGet(numberFormat$);
  return (
    <div className="space-y-1 border-t border-border pt-2 empty:hidden">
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

// Activating an account is a server-side switch, so it stays an explicit
// command: a button that reports the confirmed account with `aria-pressed`,
// never a radio whose arrow keys would change the account while browsing.
function OAuthAccountActivateButton({
  actionPending,
  detail,
  accessibleIdentity,
  isActive,
  onActivate,
}: {
  readonly actionPending: boolean;
  readonly detail: string | null | undefined;
  readonly accessibleIdentity: string;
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
  return (
    <Button
      type="button"
      variant="quiet"
      size="xs"
      className={cn(
        "h-auto min-h-6 max-w-full shrink-0 gap-1 rounded-md px-1.5 text-xs font-medium whitespace-normal wrap-anywhere [&_svg]:size-3.5",
        isActive
          ? "bg-emerald-500/10 text-emerald-700 disabled:opacity-100 dark:text-emerald-400"
          : "bg-gray-50 hover:bg-state-hover pointer-coarse:min-h-9 @3xl:pointer-fine:opacity-0 @3xl:pointer-fine:group-hover/account:opacity-100 @3xl:pointer-fine:group-focus-within/account:opacity-100",
      )}
      aria-label={accessibleLabel}
      aria-pressed={isActive}
      disabled={isActive || actionPending}
      onClick={onActivate}
    >
      {isActive && <Check aria-hidden />}
      {action}
    </Button>
  );
}

function OAuthAccountIdentity({
  row,
  action,
  detail,
  identity,
}: {
  readonly action: ReactNode;
  readonly row: PersonalAccountRow;
  readonly detail: string | null | undefined;
  readonly identity: string | null;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const twoDecimalMaxFormat = useGet(twoDecimalMaxFormat$);
  const { account, windows } = row;
  const updatedAt = windows.size > 0 ? account.subscriptionUsageCachedAt : null;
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

  const showStatus = account.needsReconnect || (!updatedAt && !creditBalance);
  return (
    <div className="min-w-0">
      <div className="flex min-w-0 items-center gap-1.5">
        {identity ? (
          <AccountDetails
            row={row}
            identity={identity}
            workspace={detail}
            credits={creditBalance?.text}
          />
        ) : (
          <ConnectorEntryStatus
            label={statusLabel}
            tone={account.needsReconnect ? "warning" : "success"}
          />
        )}
        {action}
      </div>
      <div className="mt-0.5 flex min-w-0 flex-wrap items-center gap-x-1 text-xs text-muted-foreground wrap-anywhere empty:hidden">
        {identity && showStatus && (
          <ConnectorEntryStatus
            label={statusLabel}
            tone={account.needsReconnect ? "warning" : "success"}
          />
        )}
        {creditBalance && (
          <span>
            {t(
              ($) => {
                return $.settings.models.personal.compactCredits;
              },
              { value: creditBalance.value },
            )}
          </span>
        )}
        {creditBalance && updatedAt && <span aria-hidden>·</span>}
        {updatedAt && (
          <SubscriptionUsageUpdatedAt compact timestamp={updatedAt} />
        )}
      </div>
    </div>
  );
}

function AccountDetails({
  row,
  identity,
  workspace,
  credits,
}: {
  readonly row: PersonalAccountRow;
  readonly identity: string;
  readonly workspace: string | null | undefined;
  readonly credits: string | undefined;
}) {
  const { t } = useTranslation();
  const { account, windows } = row;
  const plan = formatSubscriptionPlan(account);
  return (
    <Dialog>
      <Tooltip>
        <TooltipTrigger
          render={
            <DialogTrigger
              render={
                <Button
                  variant="quiet"
                  size="xs"
                  className="-mx-1 h-auto min-h-6 min-w-0 rounded-md px-1 text-sm font-medium text-foreground"
                >
                  <span className="truncate">{identity}</span>
                </Button>
              }
            />
          }
        />
        <TooltipContent
          side="bottom"
          align="start"
          sideOffset={8}
          className="max-w-[var(--available-width)] wrap-anywhere"
        >
          {identity}
          {workspace && <span className="block">{workspace}</span>}
        </TooltipContent>
      </Tooltip>
      <DialogContent
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
        contentClassName="text-sm wrap-anywhere"
      >
        <DialogHeader>
          <DialogTitle className="pr-8">{identity}</DialogTitle>
          <DialogDescription>
            {[workspace, personalProviderTitle(account.type, t), plan]
              .filter(Boolean)
              .join(" · ")}
          </DialogDescription>
        </DialogHeader>
        {account.needsReconnect ? (
          <span>
            {t(($) => {
              return $.settings.models.personal.status.stale;
            })}
          </span>
        ) : (
          <>
            {windows.size === 0 && (
              <span className="text-muted-foreground">
                {t(($) => {
                  return $.settings.models.personal.waitingForUsage;
                })}
              </span>
            )}
            {Array.from(windows, ([key, item]) => {
              return <SubscriptionUsageWindowDetails key={key} item={item} />;
            })}
            {credits && <span>{credits}</span>}
            <AccountUsageDetails account={account} />
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}

function OAuthAccountTableRowSkeleton({ grid }: { readonly grid: string }) {
  return (
    <div
      role="row"
      data-testid="oauth-account-table-skeleton"
      className={cn(grid, "min-h-20 py-4")}
    >
      <div role="cell" className="min-w-0 space-y-2">
        <Skeleton className="h-4 w-36 max-w-full" />
        <Skeleton className="h-3 w-20 max-w-full" />
      </div>
      <div role="cell">
        <Skeleton className="h-5 w-12" />
      </div>
      <div
        role="cell"
        className="col-span-full grid grid-cols-2 gap-4 @3xl:col-span-1"
      >
        <Skeleton className="h-7" />
        <Skeleton className="h-7" />
      </div>
      <div role="cell" className={ACCOUNT_MENU_CLASS}>
        <Skeleton className="size-8" />
      </div>
    </div>
  );
}

function OAuthAccountMenu({
  actionPending,
  onActivate,
  onReset,
  onReconnect,
  onDisconnect,
}: {
  readonly actionPending: boolean;
  readonly onActivate: (() => void) | undefined;
  readonly onReset: (() => void) | undefined;
  readonly onReconnect: () => void;
  readonly onDisconnect: () => void;
}) {
  const { t } = useTranslation();
  const menuItems = [
    {
      label: t(($) => {
        return $.settings.models.personal.useAccount;
      }),
      onSelect: onActivate,
    },
    {
      label: t(($) => {
        return $.settings.models.actions.resetUsage;
      }),
      onSelect: onReset,
    },
    {
      label: t(($) => {
        return $.settings.models.personal.reconnectAccount;
      }),
      onSelect: onReconnect,
    },
    {
      label: t(($) => {
        return $.settings.models.personal.disconnectAccount;
      }),
      onSelect: onDisconnect,
    },
  ];

  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <IconButton
            showTooltip
            className="size-8 shrink-0 text-muted-foreground hover:text-foreground"
            aria-label={t(($) => {
              return $.settings.shared.moreOptions;
            })}
          />
        }
      >
        <Ellipsis size={16} />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-44">
        {menuItems.map((item) => {
          return (
            item.onSelect && (
              <DropdownMenuItem
                key={item.label}
                disabled={actionPending}
                onClick={item.onSelect}
              >
                {item.label}
              </DropdownMenuItem>
            )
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
    nonBlank(dialog.account.accountEmail) ??
    nonBlank(dialog.account.workspaceName) ??
    personalProviderTitle(dialog.account.type, t);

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
