import {
  Button,
  type ButtonProps,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui";
import {
  useGet,
  useLastResolved,
  useLoadableState,
  useSet,
} from "ccstate-react";
import { ChevronRight, Cpu } from "lucide-react";
import { useTranslation } from "react-i18next";
import { thirdPartySubscriptions$ } from "../../signals/external/third-party-subscriptions.ts";
import { subscriptionReload$ } from "../../signals/external/user-models.ts";
import {
  connectSubscriptionLinkingProvider$,
  linkableSubscriptions$,
  subscriptionLinkingUnlinked$,
  trackSubscriptionLinkingOpened$,
  type SubscriptionLinkingProvider,
  type SubscriptionLinkingSource,
} from "../../signals/okou-page/subscription-linking.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { AntigravitySignInDialog } from "./components/settings/antigravity-device-auth-dialog.tsx";
import { PersonalClaudeCodeDeviceAuthDialog } from "./components/settings/claude-code-device-auth-dialog.tsx";
import { GrokDeviceAuthDialog } from "./components/settings/grok-device-auth-dialog.tsx";
import { PersonalCodexDeviceAuthDialog } from "./components/settings/codex-device-auth-dialog.tsx";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";
import { personalProviderTitle } from "./components/settings/provider-ui-config.ts";
import { AccountCodexResetDialog } from "./sidebar-subscriptions.tsx";

/** True once the member is known to have no personal subscription. */
export function useSubscriptionLinkingAvailable(): boolean {
  return useLastResolved(subscriptionLinkingUnlinked$) === true;
}

export function useConnectProvider(source: SubscriptionLinkingSource) {
  const { t } = useTranslation();
  const connect = useSet(connectSubscriptionLinkingProvider$);
  const pageSignal = useGet(pageSignal$);
  const marks = useLastResolved(linkableSubscriptions$) ?? [];
  // Keep known accounts out of the menu while reloading. A model can
  // appear later than its account, and Grok has no model in the preview.
  const accounts = useLastResolved(thirdPartySubscriptions$);
  const loading = useLoadableState(thirdPartySubscriptions$) === "loading";
  const { onlyProvider } = useGet(subscriptionReload$);
  return {
    marks,
    providers: marks.filter((type) => {
      if (type === "grok") {
        return (
          !loading && accounts !== undefined && !accounts.grokAccounts?.length
        );
      }
      if (accounts === undefined) {
        // Only the first-account menus have already checked that the list
        // was empty. A reopened model panel has no previous snapshot.
        return loading && source !== "composer_model_panel";
      }
      return !accounts.subscriptions.some((account) => {
        return account.type === type;
      });
    }),
    disabled: (type: SubscriptionLinkingProvider) => {
      return loading && (!onlyProvider || onlyProvider === type);
    },
    title: personalProviderTitle,
    detail: (type: SubscriptionLinkingProvider) => {
      if (type === "grok") {
        return t(($) => {
          return $.settings.models.deviceAuth.deviceCode.label;
        });
      }
      if (type === "antigravity") {
        return t(($) => {
          return $.settings.models.personal.antigravityPlans;
        });
      }
      return type === "codex-oauth-token"
        ? t(($) => {
            return $.settings.models.personal.codexPlans;
          })
        : t(($) => {
            return $.settings.models.personal.claudePlans;
          });
    },
    connect: (type: SubscriptionLinkingProvider) => {
      detach(connect(source, type, pageSignal), Reason.DomCallback);
    },
  };
}

/** A provider's name and its plan or sign-in details. */
export function SubscriptionPlanRowText({
  title,
  detail,
  detailId,
}: {
  title: string;
  detail: string;
  detailId?: string;
}) {
  return (
    <span className="flex min-w-0 flex-1 flex-col">
      <span className="truncate">{title}</span>
      <span id={detailId} className="truncate text-xs text-muted-foreground">
        {detail}
      </span>
    </span>
  );
}

/**
 * The provider marks at rest take the composer's muted icon colour, so the
 * slot reads as one more quiet control; hover and the open menu restore the
 * brand colours.
 */
function SubscriptionProviderMarks({
  providers,
}: {
  readonly providers: readonly SubscriptionLinkingProvider[];
}) {
  return (
    <span
      aria-hidden="true"
      className="flex items-center gap-1 @max-[24rem]/composer:gap-0 opacity-70 brightness-0 transition-[filter] group-hover:opacity-100 group-hover:brightness-100 group-data-popup-open:opacity-100 group-data-popup-open:brightness-100 dark:invert dark:group-hover:invert-0 dark:group-data-popup-open:invert-0"
    >
      {providers.map((type) => {
        return <ProviderIcon key={type} type={type} size={16} />;
      })}
    </span>
  );
}

/**
 * The first-link menu occupies the model slot while the member has only Auto
 * and no linked account. A linked account may not yet have runnable models.
 */
export function SubscriptionLinkingComposerMenu({
  shape,
}: {
  readonly shape: ButtonProps["shape"];
}) {
  const { t } = useTranslation();
  const trackOpened = useSet(trackSubscriptionLinkingOpened$);
  const { marks, providers, title, detail, connect, disabled } =
    useConnectProvider("composer_model_slot");
  const label = t(($) => {
    return $.settings.models.personal.autoTitle;
  });
  const autoLabel = t(($) => {
    return $.settings.models.picker.auto;
  });
  return (
    <DropdownMenu
      onOpenChange={(open) => {
        if (open) {
          trackOpened("composer_model_slot");
        }
      }}
    >
      <TooltipProvider delay={300}>
        <Tooltip>
          <DropdownMenuTrigger
            render={
              <TooltipTrigger
                render={
                  <Button
                    type="button"
                    variant="quiet"
                    size="sm"
                    shape={shape}
                    className="group shrink-0 gap-1 px-2 @max-[24rem]/composer:px-1"
                    aria-label={label}
                  />
                }
              />
            }
          >
            <SubscriptionProviderMarks providers={marks} />
          </DropdownMenuTrigger>
          <TooltipContent side="top" className="text-xs">
            {label}
          </TooltipContent>
        </Tooltip>
      </TooltipProvider>
      <DropdownMenuContent
        side="top"
        align="end"
        sideOffset={8}
        aria-label={label}
        className="w-[304px] max-w-[calc(100vw-16px)]"
      >
        <DropdownMenuRadioGroup
          value="auto"
          aria-label={t(($) => {
            return $.settings.models.picker.chatModels;
          })}
        >
          <DropdownMenuRadioItem
            value="auto"
            label={autoLabel}
            aria-label={autoLabel}
            aria-describedby="subscription-linking-auto-detail"
            closeOnClick
            className="pr-2"
          >
            <ProviderIcon type="built-in" size={16} />
            <SubscriptionPlanRowText
              title={autoLabel}
              detail={t(($) => {
                return $.settings.models.personal.autoCredits;
              })}
              detailId="subscription-linking-auto-detail"
            />
            <DropdownMenuRadioItemIndicator />
          </DropdownMenuRadioItem>
        </DropdownMenuRadioGroup>
        <DropdownMenuGroup>
          <DropdownMenuLabel>
            {t(($) => {
              return $.settings.models.personal.ownPlan;
            })}
          </DropdownMenuLabel>
          {providers.map((type) => {
            const detailId = `subscription-linking-${type}-plans`;
            return (
              <DropdownMenuItem
                key={type}
                label={title(type)}
                disabled={disabled(type)}
                aria-label={title(type)}
                aria-describedby={detailId}
                className="pr-2"
                onClick={() => {
                  connect(type);
                }}
              >
                <ProviderIcon type={type} size={16} />
                <SubscriptionPlanRowText
                  title={title(type)}
                  detail={detail(type)}
                  detailId={detailId}
                />
                <span className="shrink-0 text-xs text-muted-foreground">
                  {t(($) => {
                    return $.settings.models.personal.connect;
                  })}
                </span>
              </DropdownMenuItem>
            );
          })}
        </DropdownMenuGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

/** One row per subscription; each opens that provider's sign-in. */
export function SubscriptionLinkingProviderItems({
  source,
}: {
  source: "account_menu" | "me_page";
}) {
  const { providers, title, connect, disabled } = useConnectProvider(source);
  return (
    <>
      {providers.map((type) => {
        return (
          <DropdownMenuItem
            key={type}
            className="gap-3 px-3"
            disabled={disabled(type)}
            onClick={() => {
              connect(type);
            }}
          >
            <ProviderIcon type={type} size={18} />
            <span>{title(type)}</span>
          </DropdownMenuItem>
        );
      })}
    </>
  );
}

/**
 * The account menu and composer share the shortcut to link a first account.
 * Once linked, members manage their accounts in Settings.
 */
export function SubscriptionLinkingMenuItem() {
  const { t } = useTranslation();
  const available = useSubscriptionLinkingAvailable();
  if (!available) {
    return null;
  }
  return (
    <DropdownMenuSub>
      <DropdownMenuSubTrigger className="gap-3 px-3">
        <Cpu size={18} aria-hidden="true" />
        <span className="flex-1">
          {t(($) => {
            return $.settings.models.personal.autoTitle;
          })}
        </span>
        <ChevronRight size={14} aria-hidden="true" />
      </DropdownMenuSubTrigger>
      <DropdownMenuSubContent className="w-[220px]">
        <SubscriptionLinkingProviderItems source="account_menu" />
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

/** Me and the account menu offer the same subscriptions. */
export function useSubscriptionLinkingEntry() {
  const { t } = useTranslation();
  const available = useSubscriptionLinkingAvailable();
  const trackOpened = useSet(trackSubscriptionLinkingOpened$);
  return {
    available,
    label: t(($) => {
      return $.settings.models.personal.autoTitle;
    }),
    onOpenChange: (open: boolean) => {
      if (open) {
        trackOpened("me_page");
      }
    },
  };
}

// Me and the sidebar can be mounted together, so the shell owns the dialogs.
export function PersonalSubscriptionDialogs() {
  return (
    <>
      <PersonalClaudeCodeDeviceAuthDialog />
      <PersonalCodexDeviceAuthDialog />
      <AntigravitySignInDialog />
      <GrokDeviceAuthDialog />
      <AccountCodexResetDialog />
    </>
  );
}
