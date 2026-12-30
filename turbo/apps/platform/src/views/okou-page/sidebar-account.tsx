import { SIDEBAR_IDENTITY_CLASS } from "./sidebar-surface.ts";
import { managedByDesktop } from "../../lib/desktop-chat.ts";
import type { ReactNode } from "react";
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
  ChevronDown,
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
  cn,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubTrigger,
  DropdownMenuSubContent,
} from "@okouai/ui";
import { currentUserInfo$ } from "../../signals/auth.ts";
import {
  useAccountSessions,
  type SessionAccount,
} from "../components/account-sessions.ts";
import { openClerkAccountSettings$ } from "../../signals/clerk-account-settings.ts";
import { openClerkAddAccount$ } from "../../signals/clerk-add-account.ts";
import {
  confirmAccountMenuCodexUsageReset$,
  refreshAccountMenuOnOpen$,
} from "../../signals/okou-page/account-menu-subscriptions.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  macWorkspaceTitlebar$,
  type AccountAction,
} from "../../signals/okou-page/nav.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import {
  openDefaultSettings$,
  openSettingsDialogAt$,
  type SettingsSection,
} from "../../signals/okou-page/settings/settings-dialog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import {
  billingStatusAsync$,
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
import { OrgSwitcher, PendingInvitationsBadge } from "./org-switcher.tsx";
import { AccountHelpMenu } from "./account-help-menu.tsx";
import { SubscriptionLinkingMenuItem } from "./subscription-linking.tsx";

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

interface AccountDisplay {
  name: string;
  email: string;
  initial: string;
  imageUrl: string | undefined;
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
  expanded: boolean,
  workspaceMenu: boolean,
) {
  const size = expanded ? "sm" : "md+";
  const avatar = visible ? (
    <UserAvatar
      imageUrl={display.imageUrl}
      name={display.name}
      initial={display.initial}
      size={size}
      shape={avatarShape}
    />
  ) : (
    <ThumbnailPlaceholder size={size} shape={avatarShape} />
  );
  return (
    <Button
      showTooltip={!expanded}
      type="button"
      variant="quiet"
      size={expanded ? "default" : "icon"}
      aria-label={display.name}
      className={
        expanded
          ? cn(SIDEBAR_IDENTITY_CLASS, "min-w-0 flex-1 justify-start")
          : "shrink-0 p-0"
      }
    >
      {workspaceMenu ? (
        <span className="relative shrink-0">
          {avatar}
          <PendingInvitationsBadge />
        </span>
      ) : (
        avatar
      )}
      {expanded && visible && (
        <>
          <span className="truncate text-sm font-medium">{display.name}</span>
          <ChevronDown className="text-muted-foreground" />
        </>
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
  showSubscriptions,
}: {
  onOpenCreditBalance: () => void;
  onOpenModel: () => void;
  onResetCodexUsage: (resetCredits: number | null) => void;
  resetPending: boolean;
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
}: {
  combinedCredit: boolean;
  onOpenCreditBalance: () => void;
  onOpenModel: () => void;
  onResetCodexUsage: (resetCredits: number | null) => void;
  resetPending: boolean;
}) {
  const { creditLabel, loading: creditLoading } =
    useCreditBalance(combinedCredit);
  const { loading: subscriptionsLoading, rows } = useSubscriptionUsageRows();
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

function AppSettingsGroup({
  labEnabled,
  onAccountAction,
  onOpenSettings,
}: {
  labEnabled: boolean;
  onAccountAction: (action: AccountAction) => void;
  onOpenSettings: () => void;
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
    </>
  );
}

function AccountSettingsItem({
  onOpenAccountSettings,
}: {
  onOpenAccountSettings: () => void;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenuItem onClick={onOpenAccountSettings} className="gap-3 px-3">
      <UserRoundCog size={18} />
      <span>
        {t(($) => {
          return $.settings.accountMenu.accountSettings;
        })}
      </span>
    </DropdownMenuItem>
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
      data-mac-account="signOut"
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
  const labEnabled = features?.[FeatureSwitchKey.Lab] ?? false;
  const current = accounts.find((a) => {
    return a.isActive;
  });
  const sessionKey = clerk?.session?.id ?? current?.sessionId ?? user?.id;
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
    sessionKey,
    labEnabled,
  };
}

export function useAccountActions(
  { clerk }: Pick<ReturnType<typeof useAccountProfile>, "clerk">,
  onAccountAction?: (action: AccountAction) => void,
) {
  const openSettings = useSet(openSettingsDialogAt$);
  const openDefaultSettings = useSet(openDefaultSettings$);
  const pageSignal = useGet(pageSignal$);
  const openAccountSettings = useSet(openClerkAccountSettings$);
  const openClerkAddAccount = useSet(openClerkAddAccount$);

  const handleAccountAction = (action: AccountAction) => {
    if (action === "signout") {
      if (managedByDesktop("signOut")) {
        return;
      }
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
    if (managedByDesktop()) {
      return;
    }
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
    detach(openDefaultSettings(pageSignal), Reason.DomCallback);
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

function useAccountCodexResetAction() {
  const [resetLoadable, confirmReset] = useLoadableSet(
    confirmAccountMenuCodexUsageReset$,
  );
  const pageSignal = useGet(pageSignal$);
  const actionPending = resetLoadable.state === "loading";
  const resetError =
    resetLoadable.state === "hasError" ? String(resetLoadable.error) : null;

  const handleConfirmCodexReset = () => {
    detach(confirmReset(pageSignal), Reason.DomCallback);
  };

  return { resetError, actionPending, handleConfirmCodexReset };
}

export function useAccountCodexReset() {
  const action = useAccountCodexResetAction();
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
  expanded = false,
  afterAccount,
  onAccountAction,
  showSubscriptionEntry = false,
  showKeyboardShortcuts = false,
}: {
  onAccountAction?: (action: AccountAction) => void;
  expanded?: boolean;
  afterAccount?: ReactNode;
  showSubscriptionEntry?: boolean;
  /** Only surfaces that mount the shortcut help dialog list it under Help. */
  showKeyboardShortcuts?: boolean;
}) {
  const profile = useAccountProfile();
  const { accountDisplay, accountVisible, others, sessionKey, labEnabled } =
    profile;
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
  const resetAction = useAccountCodexResetAction();
  const setResetDialog = useSet(setAccountMenuCodexResetDialog$);
  const handleOpenCodexReset = (resetCredits: number | null) => {
    setResetDialog({ open: true, resetCredits });
  };
  const refreshAccountMenu = useSet(refreshAccountMenuOnOpen$);
  const pageSignal = useGet(pageSignal$);
  // The account mark aligns with the rounded-square workspace logo in the rail.
  const avatarShape = "square";
  const workspaceMenu = useGet(macWorkspaceTitlebar$) && expanded;

  const handleMenuOpenChange = (open: boolean) => {
    if (!open) {
      return;
    }
    detach(refreshAccountMenu(pageSignal), Reason.DomCallback);
  };

  const subscriptionEntry = showSubscriptionEntry && (
    <SidebarSubscriptionUsage
      onOpenSettings={expanded ? handleOpenSettings : undefined}
      resetPending={resetAction.actionPending}
    />
  );
  return (
    <>
      <EmbeddedGuide />
      {!expanded && subscriptionEntry}
      <DropdownMenu onOpenChange={handleMenuOpenChange}>
        <DropdownMenuTrigger
          render={renderAccountTrigger(
            accountDisplay,
            accountVisible,
            avatarShape,
            expanded,
            workspaceMenu,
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
          {workspaceMenu && <OrgSwitcher submenu />}
          <AccountUsageGroup
            onOpenCreditBalance={handleOpenCreditBalance}
            onOpenModel={handleOpenModel}
            onResetCodexUsage={handleOpenCodexReset}
            resetPending={resetAction.actionPending}
            key={sessionKey}
            showSubscriptions={!showSubscriptionEntry}
          />
          <AppSettingsGroup
            labEnabled={labEnabled}
            onAccountAction={handleAccountAction}
            onOpenSettings={handleOpenSettings}
          />
          <ExtraAccountActions />
          <AccountHelpMenu showKeyboardShortcuts={showKeyboardShortcuts} />
          <DropdownMenuSeparator />
          <AccountSettingsItem
            onOpenAccountSettings={handleOpenAccountSettings}
          />
          <AccountManagementGroup
            others={others}
            onSwitchSession={handleSwitchSession}
            onAddAccount={handleAddAccount}
          />
          <SignOutItem onAccountAction={handleAccountAction} />
        </DropdownMenuContent>
      </DropdownMenu>
      {afterAccount}
      {expanded && subscriptionEntry}
      <AccountCodexResetDialog {...resetAction} />
    </>
  );
}
