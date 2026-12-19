// TODO(#8609): split large components to comply with max-lines-per-function (128)
// oxlint-disable max-lines-per-function
import {
  useGet,
  useLoadable,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  LogOut,
  Plus,
  ChevronRight,
  Settings,
  UserRoundCog,
  ArrowRightLeft,
  DatabaseBackup,
  FlaskConical,
  Coins,
} from "lucide-react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  Button,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubTrigger,
  DropdownMenuSubContent,
} from "@okouai/ui";
import { clerk$, currentUserInfo$ } from "../../signals/auth.ts";
import {
  accountSettingsDialogEnabled$,
  openClerkAccountSettings$,
} from "../../signals/clerk-account-settings.ts";
import { openClerkAddAccount$ } from "../../signals/clerk-add-account.ts";
import {
  confirmAccountMenuCodexUsageReset$,
  reloadAccountMenuSubscriptionUsageRows$,
  type AccountMenuSubscriptionUsageRowsCacheKey,
} from "../../signals/okou-page/account-menu-subscriptions.ts";
import { detach, Reason } from "../../signals/utils.ts";
import type { AccountAction } from "../../signals/okou-page/nav.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import {
  openSettingsDialogAt$,
  type SettingsSection,
} from "../../signals/okou-page/settings/settings-dialog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import {
  billingStatusAsync$,
  reloadAccountMenuCreditBalances$,
  usagePackCreditsAsync$,
} from "../../signals/okou-page/billing.ts";
import {
  accountMenuCodexResetDialog$,
  setAccountMenuCodexResetDialog$,
} from "../../signals/okou-page/settings/personal-model-providers.ts";
import { CodexResetUsageDialog } from "./components/preferences/codex-reset-usage-dialog.tsx";
import {
  AccountMenuSubscriptionsPanel,
  useSubscriptionUsageRows,
} from "./sidebar-subscriptions.tsx";
import { ThumbnailPlaceholder, UserAvatar } from "../components/avatar.tsx";
import { i18n } from "../../i18n/index.ts";
import { numberFormat$ } from "../../signals/locale-formatters.ts";
import { SidebarSubscriptionUsage } from "./sidebar-subscription-entry.tsx";
import { EmbeddedGuide } from "./embedded-guide.tsx";
import { AccountHelpMenu } from "./account-help-menu.tsx";
import { SubscriptionLinkingMenuItem } from "./subscription-linking.tsx";
import { subscriptionLinkingEnabled$ } from "../../signals/okou-page/subscription-linking.ts";
import { reloadThirdPartySubscriptions$ } from "../../signals/external/third-party-subscriptions.ts";

interface SessionAccount {
  sessionId: string;
  name: string;
  email: string;
  initial: string;
  imageUrl: string | undefined;
  isActive: boolean;
}

function formatCreditBalance(
  credits: number,
  numberFormat: Intl.NumberFormat,
): string {
  return i18n.t(
    ($) => {
      return $.settings.accountMenu.creditBalance;
    },
    {
      count: credits,
      value: numberFormat.format(credits),
    },
  );
}

function useAccountSessions() {
  const { t } = useTranslation();
  const clerkLoadable = useLoadable(clerk$);
  const clerk = clerkLoadable.state === "hasData" ? clerkLoadable.data : null;

  const currentSessionId = clerk?.session?.id;
  const accounts: SessionAccount[] = (clerk?.client?.sessions ?? [])
    .filter((s) => {
      return s.status === "active";
    })
    .map((s) => {
      return {
        sessionId: s.id,
        name:
          s.user?.fullName ??
          t(($) => {
            return $.settings.accountMenu.userFallback;
          }),
        email: s.user?.primaryEmailAddress?.emailAddress ?? "",
        initial: s.user?.fullName
          ? s.user.fullName.charAt(0).toUpperCase()
          : "U",
        imageUrl: s.user?.imageUrl,
        isActive: s.id === currentSessionId,
      };
    });

  return { clerk, accounts };
}

interface AccountDisplay {
  name: string;
  email: string;
  initial: string;
  imageUrl: string | undefined;
}

function subscriptionRowsCacheKeyFrom({
  clerk,
  current,
  user,
}: {
  clerk: { session?: { id?: string } | null } | null;
  current: SessionAccount | undefined;
  user: { id: string } | undefined;
}): AccountMenuSubscriptionUsageRowsCacheKey {
  return clerk?.session?.id ?? current?.sessionId ?? user?.id ?? null;
}

function accountDisplayFrom(
  user:
    | {
        fullName: string | null;
        imageUrl: string | undefined;
        primaryEmailAddress: { emailAddress: string } | null;
      }
    | undefined,
  fallback: SessionAccount | undefined,
  userFallback: string,
): AccountDisplay {
  const name = user?.fullName ?? fallback?.name ?? userFallback;
  return {
    name,
    email: user?.primaryEmailAddress?.emailAddress ?? fallback?.email ?? "",
    initial: name.charAt(0).toUpperCase(),
    imageUrl: user?.imageUrl ?? fallback?.imageUrl,
  };
}

/**
 * Until the session or the user record arrives there is no one to show, so the
 * mark and the name stay empty rather than showing the generic "User" and its
 * initial, which then change into the real account.
 */
function renderAccountTrigger(
  display: AccountDisplay,
  visible: boolean,
  avatarShape: "circle" | "square",
) {
  return (
    <Button
      showTooltip
      type="button"
      variant="quiet"
      size="icon"
      aria-label={display.name}
      className="shrink-0 p-0"
    >
      {visible ? (
        <UserAvatar
          imageUrl={display.imageUrl}
          name={display.name}
          initial={display.initial}
          size="md+"
          shape={avatarShape}
        />
      ) : (
        <ThumbnailPlaceholder size="md+" shape={avatarShape} />
      )}
    </Button>
  );
}

function CurrentAccountHeader({
  display,
  visible,
}: {
  display: AccountDisplay;
  visible: boolean;
}) {
  if (!visible) {
    return null;
  }
  return (
    <>
      <div className="px-3 py-3">
        <div className="flex items-center gap-3">
          <UserAvatar
            imageUrl={display.imageUrl}
            name={display.name}
            initial={display.initial}
            size="lg"
          />
          <div className="flex-1 min-w-0">
            <div className="text-sm font-medium text-foreground truncate">
              {display.name}
            </div>
            <div className="text-xs text-muted-foreground truncate">
              {display.email}
            </div>
          </div>
        </div>
      </div>
      <DropdownMenuSeparator />
    </>
  );
}

function AccountUsageGroup({
  onOpenCreditBalance,
  onOpenModel,
  onResetCodexUsage,
  resetPending,
  subscriptionRowsCacheKey,
  showSubscriptions,
}: {
  onOpenCreditBalance: () => void;
  onOpenModel: () => void;
  onResetCodexUsage: (resetCredits: number | null) => void;
  resetPending: boolean;
  subscriptionRowsCacheKey: AccountMenuSubscriptionUsageRowsCacheKey;
  showSubscriptions: boolean;
}) {
  const isAdminLoadable = useLastLoadable(isOrgAdmin$);
  const isAdmin =
    isAdminLoadable.state === "hasData" && isAdminLoadable.data === true;

  if (showSubscriptions) {
    return (
      <AccountUsageGroupWithSubscriptions
        combinedCredit={isAdmin}
        onOpenCreditBalance={onOpenCreditBalance}
        onOpenModel={onOpenModel}
        onResetCodexUsage={onResetCodexUsage}
        resetPending={resetPending}
        subscriptionRowsCacheKey={subscriptionRowsCacheKey}
      />
    );
  }
  return (
    <AccountCreditBalanceGroup
      combinedCredit={isAdmin}
      onOpenCreditBalance={onOpenCreditBalance}
    />
  );
}

/**
 * Administrators see available credits from each wallet independently;
 * organization debt cannot cancel a member's prepaid package.
 */
export function useCreditBalance(combined: boolean): {
  readonly creditLabel: string | null;
  readonly loading: boolean;
} {
  const numberFormat = useGet(numberFormat$);
  const billingLoadable = useLastLoadable(billingStatusAsync$);
  const usagePackLoadable = useLastLoadable(usagePackCreditsAsync$);
  const organizationCredits =
    combined && billingLoadable.state === "hasData"
      ? billingLoadable.data.credits
      : null;
  const usagePackCredits =
    usagePackLoadable.state === "hasData"
      ? usagePackLoadable.data.totalCredits
      : null;
  const waitingForOrganization =
    combined &&
    billingLoadable.state === "loading" &&
    organizationCredits === null;
  const waitingForUsagePack =
    usagePackLoadable.state === "loading" && usagePackCredits === null;
  const credits = !combined
    ? usagePackCredits
    : organizationCredits !== null && !waitingForUsagePack
      ? Math.max(organizationCredits, 0) + (usagePackCredits ?? 0)
      : null;
  return {
    creditLabel:
      credits !== null ? formatCreditBalance(credits, numberFormat) : null,
    loading: waitingForOrganization || waitingForUsagePack,
  };
}

function AccountUsageGroupWithSubscriptions({
  combinedCredit,
  onOpenCreditBalance,
  onOpenModel,
  onResetCodexUsage,
  resetPending,
  subscriptionRowsCacheKey,
}: {
  combinedCredit: boolean;
  onOpenCreditBalance: () => void;
  onOpenModel: () => void;
  onResetCodexUsage: (resetCredits: number | null) => void;
  resetPending: boolean;
  subscriptionRowsCacheKey: AccountMenuSubscriptionUsageRowsCacheKey;
}) {
  const { creditLabel, loading: creditLoading } =
    useCreditBalance(combinedCredit);
  const { loading: subscriptionsLoading, rows } = useSubscriptionUsageRows({
    cacheKey: subscriptionRowsCacheKey,
  });
  const showCredit = creditLoading || creditLabel !== null;
  const showSubscriptions = subscriptionsLoading || rows.length > 0;

  if (!showCredit && !showSubscriptions) {
    return null;
  }

  return (
    <>
      {showCredit ? (
        <CreditBalanceItem
          creditLabel={creditLabel}
          loading={creditLoading}
          onOpenCreditBalance={onOpenCreditBalance}
        />
      ) : null}
      <SubscriptionLinkingMenuItem />
      {showCredit && showSubscriptions ? <DropdownMenuSeparator /> : null}
      {showSubscriptions ? (
        <AccountMenuSubscriptionsPanel
          loading={subscriptionsLoading}
          onOpenUsage={onOpenModel}
          onResetCodexUsage={onResetCodexUsage}
          resetPending={resetPending}
          rows={rows}
        />
      ) : null}
      <DropdownMenuSeparator />
    </>
  );
}

function AccountCreditBalanceGroup({
  combinedCredit,
  onOpenCreditBalance,
}: {
  combinedCredit: boolean;
  onOpenCreditBalance: () => void;
}) {
  const { creditLabel, loading } = useCreditBalance(combinedCredit);

  if (!loading && creditLabel === null) {
    return null;
  }

  return (
    <>
      <CreditBalanceItem
        creditLabel={creditLabel}
        loading={loading}
        onOpenCreditBalance={onOpenCreditBalance}
      />
      <SubscriptionLinkingMenuItem />
      <DropdownMenuSeparator />
    </>
  );
}

function CreditBalanceItem({
  creditLabel,
  loading,
  onOpenCreditBalance,
}: {
  creditLabel: string | null;
  loading: boolean;
  onOpenCreditBalance: () => void;
}) {
  return (
    <DropdownMenuItem
      onClick={onOpenCreditBalance}
      className="gap-3 px-3"
      data-testid="account-menu-credit-balance"
    >
      <Coins size={18} className="" />
      <span className="min-w-0 flex-1 truncate text-sm tabular-nums">
        {loading ? (
          <span className="block h-4 w-24 rounded bg-muted/60" />
        ) : (
          creditLabel
        )}
      </span>
    </DropdownMenuItem>
  );
}

function UnifiedSettingsGroup({
  labEnabled,
  onAccountAction,
  onOpenSettings,
  onOpenAccountSettings,
}: {
  labEnabled: boolean;
  onAccountAction: (action: AccountAction) => void;
  onOpenSettings: () => void;
  onOpenAccountSettings?: () => void;
}) {
  const { t } = useTranslation();
  return (
    <>
      <DropdownMenuItem onClick={onOpenSettings} className="gap-3 px-3">
        <Settings size={18} className="" />
        <span>
          {t(($) => {
            return $.settings.accountMenu.settings;
          })}
        </span>
      </DropdownMenuItem>
      {onOpenAccountSettings && (
        <DropdownMenuItem
          onClick={onOpenAccountSettings}
          className="gap-3 px-3"
        >
          <UserRoundCog size={18} />
          <span>
            {t(($) => {
              return $.settings.accountMenu.accountSettings;
            })}
          </span>
        </DropdownMenuItem>
      )}
      {labEnabled && (
        <DropdownMenuItem
          onClick={() => {
            return onAccountAction("lab");
          }}
          className="gap-3 px-3"
        >
          <FlaskConical size={18} className="" />
          <span>
            {t(($) => {
              return $.settings.accountMenu.lab;
            })}
          </span>
        </DropdownMenuItem>
      )}
      <DropdownMenuSeparator />
    </>
  );
}

export function AccountSessionItems({
  accounts,
  onSwitchSession,
}: {
  accounts: readonly SessionAccount[];
  onSwitchSession: (sessionId: string) => void;
}) {
  return accounts.map((account) => {
    return (
      <DropdownMenuItem
        key={account.sessionId}
        onClick={() => {
          onSwitchSession(account.sessionId);
        }}
        className="gap-3 px-3"
      >
        <UserAvatar
          imageUrl={account.imageUrl}
          name={account.name}
          initial={account.initial}
        />
        <div className="flex-1 min-w-0">
          <div className="text-sm font-medium text-foreground truncate">
            {account.name}
          </div>
          <div className="text-xs text-muted-foreground truncate">
            {account.email}
          </div>
        </div>
      </DropdownMenuItem>
    );
  });
}

function AccountManagementGroup({
  others,
  onSwitchSession,
  onAddAccount,
}: {
  others: SessionAccount[];
  onSwitchSession: (sessionId: string) => void;
  onAddAccount: () => void;
}) {
  const { t } = useTranslation();
  if (others.length === 0) {
    return (
      <DropdownMenuItem onClick={onAddAccount} className="gap-3 px-3">
        <Plus size={18} className="" />
        <span>
          {t(($) => {
            return $.settings.accountMenu.addAccount;
          })}
        </span>
      </DropdownMenuItem>
    );
  }
  return (
    <DropdownMenuSub>
      <DropdownMenuSubTrigger className="gap-3 px-3">
        <ArrowRightLeft size={18} className="" />
        <span className="flex-1">
          {t(($) => {
            return $.settings.accountMenu.switchAccount;
          })}
        </span>
        <ChevronRight size={14} className="" />
      </DropdownMenuSubTrigger>
      <DropdownMenuSubContent className="w-[220px]">
        <AccountSessionItems
          accounts={others}
          onSwitchSession={onSwitchSession}
        />
        <DropdownMenuSeparator />
        <DropdownMenuItem onClick={onAddAccount} className="gap-3 px-3">
          <Plus size={18} className="" />
          <span>
            {t(($) => {
              return $.settings.accountMenu.addAccount;
            })}
          </span>
        </DropdownMenuItem>
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

function ExtraAccountActions() {
  const { t } = useTranslation();
  return (
    <DropdownMenuItem
      onClick={() => {
        return window.open(`${window.location.origin}/export`, "_blank");
      }}
      className="gap-3 px-3"
    >
      <DatabaseBackup size={18} className="" />
      <span>
        {t(($) => {
          return $.settings.accountMenu.exportData;
        })}
      </span>
    </DropdownMenuItem>
  );
}

function SignOutItem({
  onAccountAction,
}: {
  onAccountAction: (action: AccountAction) => void;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenuItem
      onClick={() => {
        return onAccountAction("signout");
      }}
      className="gap-3 px-3"
    >
      <LogOut size={18} className="" />
      <span>
        {t(($) => {
          return $.settings.accountMenu.signOut;
        })}
      </span>
    </DropdownMenuItem>
  );
}

export function useAccountProfile() {
  const { t } = useTranslation();
  const { clerk, accounts } = useAccountSessions();
  const userInfoLoadable = useLoadable(currentUserInfo$);
  const user =
    userInfoLoadable.state === "hasData" ? userInfoLoadable.data : undefined;
  const features = useLastResolved(featureSwitches$);
  const accountSettingsEnabled = useLastResolved(accountSettingsDialogEnabled$);
  const labEnabled = features?.[FeatureSwitchKey.Lab] ?? false;
  const current = accounts.find((a) => {
    return a.isActive;
  });
  const subscriptionRowsCacheKey = subscriptionRowsCacheKeyFrom({
    clerk,
    current,
    user,
  });
  const accountDisplay = accountDisplayFrom(
    user,
    current,
    t(($) => {
      return $.settings.accountMenu.userFallback;
    }),
  );
  const others = accounts.filter((a) => {
    return !a.isActive;
  });
  return {
    clerk,
    accountDisplay,
    accountVisible: current !== undefined || user !== undefined,
    others,
    subscriptionRowsCacheKey,
    labEnabled,
    accountSettingsEnabled,
  };
}

export function useAccountActions(
  { clerk }: Pick<ReturnType<typeof useAccountProfile>, "clerk">,
  onAccountAction?: (action: AccountAction) => void,
) {
  const openSettings = useSet(openSettingsDialogAt$);
  const pageSignal = useGet(pageSignal$);
  const openAccountSettings = useSet(openClerkAccountSettings$);
  const openClerkAddAccount = useSet(openClerkAddAccount$);

  const handleAccountAction = (action: AccountAction) => {
    if (action === "signout") {
      const sessionId = clerk?.session?.id;
      const signInUrl = clerk?.buildSignInUrl({ redirectUrl: location.href });
      detach(
        clerk?.signOut({ sessionId, redirectUrl: signInUrl }),
        Reason.DomCallback,
      );
      return;
    }
    onAccountAction?.(action);
  };

  const handleSwitchSession = (sessionId: string) => {
    const okou = window._okou;
    if (!okou) {
      throw new Error("Platform lifecycle was not initialized");
    }
    detach(
      okou.switchClerkSession(sessionId),
      Reason.DomCallback,
      "switch Clerk session",
    );
  };

  const handleAddAccount = () => {
    detach(
      openClerkAddAccount("/", pageSignal),
      Reason.DomCallback,
      "open Clerk add account dialog",
    );
  };

  const openSettingsSection = (section: SettingsSection) => {
    detach(openSettings(section, pageSignal), Reason.DomCallback);
  };

  const handleOpenAccountSettings = () => {
    detach(
      openAccountSettings(pageSignal),
      Reason.DomCallback,
      "open Clerk account settings",
    );
  };

  const handleOpenSettings = () => {
    openSettingsSection("preference");
  };

  const handleOpenCreditBalance = () => {
    openSettingsSection("usage");
  };

  const handleOpenModel = () => {
    openSettingsSection("model");
  };

  return {
    handleAccountAction,
    handleSwitchSession,
    handleAddAccount,
    handleOpenSettings,
    handleOpenAccountSettings,
    handleOpenCreditBalance,
    handleOpenModel,
  };
}

function useAccountCodexResetAction(
  subscriptionRowsCacheKey: AccountMenuSubscriptionUsageRowsCacheKey,
) {
  const [resetLoadable, confirmReset] = useLoadableSet(
    confirmAccountMenuCodexUsageReset$,
  );
  const pageSignal = useGet(pageSignal$);
  const actionPending = resetLoadable.state === "loading";
  const resetError =
    resetLoadable.state === "hasError" ? String(resetLoadable.error) : null;

  const handleConfirmCodexReset = () => {
    detach(
      confirmReset(subscriptionRowsCacheKey, pageSignal),
      Reason.DomCallback,
    );
  };

  return { resetError, actionPending, handleConfirmCodexReset };
}

export function useAccountCodexReset(
  subscriptionRowsCacheKey: AccountMenuSubscriptionUsageRowsCacheKey,
) {
  const action = useAccountCodexResetAction(subscriptionRowsCacheKey);
  const resetDialog = useGet(accountMenuCodexResetDialog$);
  const setResetDialog = useSet(setAccountMenuCodexResetDialog$);
  const handleOpenCodexReset = (resetCredits: number | null) => {
    setResetDialog({ open: true, resetCredits });
  };
  const handleCodexResetOpenChange = (open: boolean) => {
    setResetDialog({
      ...resetDialog,
      open,
    });
  };

  return {
    ...action,
    resetDialog,
    handleOpenCodexReset,
    handleCodexResetOpenChange,
  };
}

function AccountCodexResetDialog({
  actionPending,
  resetError,
  handleConfirmCodexReset,
}: ReturnType<typeof useAccountCodexResetAction>) {
  const resetDialog = useGet(accountMenuCodexResetDialog$);
  const setResetDialog = useSet(setAccountMenuCodexResetDialog$);

  return (
    <CodexResetUsageDialog
      open={resetDialog.open}
      resetCredits={resetDialog.resetCredits}
      resetting={actionPending}
      error={resetError}
      onOpenChange={(open) => {
        setResetDialog({ ...resetDialog, open });
      }}
      onConfirm={handleConfirmCodexReset}
    />
  );
}

export function AccountDropdown({
  onAccountAction,
  showSubscriptionEntry = false,
  showKeyboardShortcuts = false,
}: {
  onAccountAction?: (action: AccountAction) => void;
  showSubscriptionEntry?: boolean;
  /** Only surfaces that mount the shortcut help dialog list it under Help. */
  showKeyboardShortcuts?: boolean;
}) {
  const profile = useAccountProfile();
  const linkingEnabled = useLastResolved(subscriptionLinkingEnabled$) ?? false;
  const reloadPersonalProviders = useSet(reloadThirdPartySubscriptions$);
  const {
    accountDisplay,
    accountVisible,
    others,
    subscriptionRowsCacheKey,
    labEnabled,
  } = profile;
  const {
    handleAccountAction,
    handleSwitchSession,
    handleAddAccount,
    handleOpenSettings,
    handleOpenAccountSettings,
    handleOpenCreditBalance,
    handleOpenModel,
  } = useAccountActions(profile, onAccountAction);
  // Keep the single action owner outside popup presence so closing a menu or
  // dialog cannot reset its busy/error state while the operation is in flight.
  const resetAction = useAccountCodexResetAction(subscriptionRowsCacheKey);
  const setResetDialog = useSet(setAccountMenuCodexResetDialog$);
  const handleOpenCodexReset = (resetCredits: number | null) => {
    setResetDialog({ open: true, resetCredits });
  };
  const reloadSubscriptions = useSet(reloadAccountMenuSubscriptionUsageRows$);
  const reloadCreditBalances = useSet(reloadAccountMenuCreditBalances$);
  const pageSignal = useGet(pageSignal$);
  // The account mark aligns with the rounded-square workspace logo in the rail.
  const avatarShape = "square";

  const handleMenuOpenChange = (open: boolean) => {
    if (!open) {
      return;
    }
    // Refresh credit balances every time the menu opens so the displayed
    // remaining credits reflect the latest usage.
    detach(
      reloadCreditBalances(pageSignal),
      Reason.DomCallback,
      "reload account menu credit balances",
    );
    if (showSubscriptionEntry) {
      if (linkingEnabled) {
        // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
        reloadPersonalProviders();
      }
      return;
    }

    detach(
      reloadSubscriptions(subscriptionRowsCacheKey, pageSignal),
      Reason.DomCallback,
      "reload account menu subscriptions",
    );
  };

  return (
    <>
      <EmbeddedGuide />
      {showSubscriptionEntry && (
        <SidebarSubscriptionUsage resetPending={resetAction.actionPending} />
      )}
      <DropdownMenu onOpenChange={handleMenuOpenChange}>
        <DropdownMenuTrigger
          render={renderAccountTrigger(
            accountDisplay,
            accountVisible,
            avatarShape,
          )}
        />

        <DropdownMenuContent
          side="top"
          align="start"
          sideOffset={8}
          className="w-[240px]"
        >
          <CurrentAccountHeader
            display={accountDisplay}
            visible={accountVisible}
          />
          <AccountUsageGroup
            onOpenCreditBalance={handleOpenCreditBalance}
            onOpenModel={handleOpenModel}
            onResetCodexUsage={handleOpenCodexReset}
            resetPending={resetAction.actionPending}
            subscriptionRowsCacheKey={subscriptionRowsCacheKey}
            showSubscriptions={!showSubscriptionEntry}
          />
          <UnifiedSettingsGroup
            labEnabled={labEnabled}
            onAccountAction={handleAccountAction}
            onOpenSettings={handleOpenSettings}
            onOpenAccountSettings={
              profile.accountSettingsEnabled
                ? handleOpenAccountSettings
                : undefined
            }
          />
          <AccountManagementGroup
            others={others}
            onSwitchSession={handleSwitchSession}
            onAddAccount={handleAddAccount}
          />
          <ExtraAccountActions />
          <AccountHelpMenu showKeyboardShortcuts={showKeyboardShortcuts} />
          <DropdownMenuSeparator />
          <SignOutItem onAccountAction={handleAccountAction} />
        </DropdownMenuContent>
      </DropdownMenu>
      <AccountCodexResetDialog {...resetAction} />
    </>
  );
}
