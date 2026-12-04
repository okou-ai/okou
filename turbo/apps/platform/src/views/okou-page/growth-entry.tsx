import { ChatPageHeader } from "./chat-page-layout.tsx";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Check, ChevronDown, Coins, PlusCircle } from "lucide-react";
import {
  Button,
  buttonVariants,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@okouai/ui";
import { detach, Reason } from "../../signals/utils.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import { assistantName$ } from "../../signals/branding.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { Link } from "../router/link.tsx";
import { openSettingsDialogAt$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { slackOrgData$ } from "../../signals/okou-page/slack.ts";
import {
  billingStatusAsync$,
  usagePackCreditsAsync$,
} from "../../signals/okou-page/billing.ts";
import { orgPlanCapabilities$ } from "../../signals/okou-page/org-plan-capabilities.ts";
import { getStartedSummary$ } from "../../signals/okou-page/get-started.ts";
import { numberFormat$ } from "../../signals/locale-formatters.ts";
import { settingsIconAssetUrl } from "./components/settings/settings-icon-assets.ts";
import { SlackMark } from "./components/slack-mark.tsx";
import { GetStartedEntry } from "./get-started-entry.tsx";
import { FriendReferralEntry } from "./friend-referral-entry.tsx";

const telegramIconImg = settingsIconAssetUrl("telegram");

/** Whether the org-scoped Slack app is installed. */
function useSlackInstalled(): boolean | null {
  const loadable = useLastLoadable(slackOrgData$);
  if (loadable.state !== "hasData") {
    return null;
  }
  return loadable.data.isInstalled || loadable.data.isConnected;
}

function useCombinedCreditLabel(): string | null {
  const numberFormat = useGet(numberFormat$);
  const billingLoadable = useLastLoadable(billingStatusAsync$);
  const usagePackLoadable = useLastLoadable(usagePackCreditsAsync$);
  const orgCredits =
    billingLoadable.state === "hasData" ? billingLoadable.data.credits : null;
  const packCredits =
    usagePackLoadable.state === "hasData"
      ? usagePackLoadable.data.totalCredits
      : null;
  if (orgCredits === null || packCredits === null) {
    return null;
  }
  return numberFormat.format(Math.max(orgCredits, 0) + packCredits);
}

function GrowthCreditMenuItem({ openCredits }: { openCredits: () => void }) {
  const { t } = useTranslation();
  const creditLabel = useCombinedCreditLabel();
  if (creditLabel === null) {
    return null;
  }
  return (
    <>
      <DropdownMenuSeparator />
      <DropdownMenuItem
        className="gap-3 px-3"
        onClick={openCredits}
        data-testid="growth-credits"
      >
        <Coins className="text-muted-foreground" />
        <span className="min-w-0 flex-1 truncate">
          {t(($) => {
            return $.chat.homePage.growth.credits;
          })}
        </span>
        <span className="shrink-0 font-semibold tabular-nums">
          {creditLabel}
        </span>
      </DropdownMenuItem>
    </>
  );
}

function useGrowthActions() {
  const pageSignal = useGet(pageSignal$);
  const openSettings = useSet(openSettingsDialogAt$);
  return {
    openInvite: () => {
      detach(openSettings("people", pageSignal), Reason.DomCallback);
    },
    openCredits: () => {
      detach(openSettings("usage", pageSignal), Reason.DomCallback);
    },
  };
}

function GrowthLeadAction({
  slackInstalled,
  canInvite,
  openInvite,
}: {
  slackInstalled: boolean;
  canInvite: boolean;
  openInvite: () => void;
}) {
  const { t } = useTranslation();
  const assistantName = useGet(assistantName$);

  if (!slackInstalled || !canInvite) {
    return (
      <Link
        pathname={ROUTES.works}
        className={cn(
          buttonVariants({ variant: "quiet", size: "sm" }),
          "h-full gap-[9px] rounded-l-[11px] rounded-r-none px-[11px] pr-[9px] text-foreground",
        )}
        data-testid="growth-entry"
      >
        <SlackMark size={16} />
        <span className="text-[13px] font-medium">
          {slackInstalled
            ? t(
                ($) => {
                  return $.chat.homePage.growth.inSlack;
                },
                { assistantName },
              )
            : t(
                ($) => {
                  return $.chat.homePage.growth.addInSlack;
                },
                { assistantName },
              )}
        </span>
      </Link>
    );
  }

  return (
    <Button
      type="button"
      variant="quiet"
      size="sm"
      className="h-full gap-[9px] rounded-l-[11px] rounded-r-none px-[11px] pr-[9px] text-foreground"
      onClick={openInvite}
      data-testid="growth-entry"
    >
      <PlusCircle className="text-brand-text" />
      <span className="text-[13px] font-medium">
        {t(($) => {
          return $.chat.homePage.growth.inviteMember;
        })}
      </span>
    </Button>
  );
}

/**
 * The home page's growth entry.
 *
 * The corner names one thing — whichever growth step is still worth taking —
 * and the panel carries the rest. Slack is a one-time setup so it can be
 * finished; inviting never finishes, so it is the resting state and the entry
 * always has something to say.
 */
function GrowthEntry({
  slackInstalled,
  canInvite,
}: {
  slackInstalled: boolean;
  canInvite: boolean;
}) {
  const { t } = useTranslation();
  const assistantName = useGet(assistantName$);
  const { openInvite, openCredits } = useGrowthActions();

  return (
    <DropdownMenu>
      <div
        // 12px, not the Button default 8px: the split control and the menu it
        // opens read as one object when their outer radii agree. The surface
        // tokens name that radius, hairline and elevation, which is how the
        // Get started entry beside it in the corner spells the same three
        // decisions, so the two controls cannot drift apart.
        className="inline-flex h-8 items-stretch rounded-surface-compact border border-surface-border bg-card shadow-surface"
      >
        <GrowthLeadAction
          slackInstalled={slackInstalled}
          canInvite={canInvite}
          openInvite={openInvite}
        />

        <DropdownMenuTrigger
          render={
            <Button
              showTooltip
              type="button"
              variant="quiet"
              size="icon-sm"
              aria-label={t(($) => {
                return $.chat.actions.more;
              })}
              className="h-full w-9 rounded-l-none rounded-r-[11px] border-l border-[hsl(var(--gray-300))] data-popup-open:bg-state-hover data-popup-open:text-foreground"
              data-testid="growth-entry-menu"
            />
          }
        >
          <ChevronDown />
        </DropdownMenuTrigger>
      </div>

      <DropdownMenuContent align="end" className="w-[268px]">
        <DropdownMenuItem
          className="gap-3 px-3"
          render={<Link pathname={ROUTES.works} />}
          data-testid="growth-slack"
        >
          <SlackMark size={16} />
          <span className="min-w-0 flex-1 truncate">
            {slackInstalled
              ? t(
                  ($) => {
                    return $.chat.homePage.growth.inSlack;
                  },
                  { assistantName },
                )
              : t(
                  ($) => {
                    return $.chat.homePage.growth.addInSlack;
                  },
                  { assistantName },
                )}
          </span>
          {slackInstalled ? (
            <Check className="shrink-0 text-[#2EB67D]" />
          ) : (
            <span className="shrink-0 text-xs text-muted-foreground">
              {t(($) => {
                return $.chat.homePage.growth.connect;
              })}
            </span>
          )}
        </DropdownMenuItem>

        <DropdownMenuItem
          className="gap-3 px-3"
          render={<Link pathname={ROUTES.works} />}
        >
          <img src={telegramIconImg} alt="" className="h-4 w-4 shrink-0" />
          <span className="min-w-0 flex-1 truncate">
            {t(($) => {
              return $.chat.homePage.growth.otherChannels;
            })}
          </span>
        </DropdownMenuItem>

        {canInvite && (
          <>
            <DropdownMenuSeparator />

            <DropdownMenuItem
              className="gap-3 px-3"
              onClick={openInvite}
              data-testid="growth-invite"
            >
              <PlusCircle className="text-muted-foreground" />
              <span className="min-w-0 flex-1 truncate">
                {t(($) => {
                  return $.chat.homePage.growth.inviteMember;
                })}
              </span>
            </DropdownMenuItem>
          </>
        )}

        {/* Content is unmounted while closed, so credit requests stay lazy. */}
        <GrowthCreditMenuItem openCredits={openCredits} />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function AdminGrowthEntry() {
  const slackInstalled = useSlackInstalled();
  const capabilitiesLoadable = useLastLoadable(orgPlanCapabilities$);
  if (slackInstalled === null || capabilitiesLoadable.state !== "hasData") {
    return null;
  }
  return (
    <GrowthEntry
      slackInstalled={slackInstalled}
      canInvite={capabilitiesLoadable.data.canInviteMembers}
    />
  );
}

/**
 * Whether Get started will draw a control of its own.
 *
 * The server can still withhold the quests, and the entry renders nothing
 * when it has none. Only a pending answer counts as showing, so the corner
 * never offers the split control and then swaps it out once the quests
 * arrive. A failed status request never becomes data, so it hands the corner
 * back rather than emptying it.
 */
function useGetStartedShown(): boolean {
  const summaryLoadable = useLastLoadable(getStartedSummary$);
  if (summaryLoadable.state === "loading") {
    return true;
  }
  return summaryLoadable.state === "hasData" && summaryLoadable.data.total > 0;
}

function AdminGrowthEntrySlot() {
  const isAdminLoadable = useLastLoadable(isOrgAdmin$);
  const isAdmin = isAdminLoadable.state === "hasData" && isAdminLoadable.data;
  const getStartedShown = useGetStartedShown();
  // The corner names one thing. Get started already carries inviting and
  // Slack as its own rows, so wherever it appears it replaces the split
  // control — for every role, since a member can connect, build, share and
  // check in alone. Where it does not, the split control remains the admin's
  // entry. Friend referrals have their own independently gated entry.
  return isAdmin && !getStartedShown ? <AdminGrowthEntry /> : null;
}

export function GrowthEntryHeader({ children }: { children?: ReactNode }) {
  // The labelled entry closes the row and the icon buttons lead into it. An
  // icon pair at the far end of a row reads as stray chrome hung off a
  // labelled control rather than as part of the corner, and the corner is
  // what the entry's `align="end"` menu is drawn against.
  const entries = (
    <>
      {children}
      <FriendReferralEntry />
      <GetStartedEntry />
      <AdminGrowthEntrySlot />
    </>
  );
  return (
    <ChatPageHeader className="hidden justify-end gap-2 md:flex">
      {entries}
    </ChatPageHeader>
  );
}
