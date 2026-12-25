import { surfaceVariants } from "@okouai/ui";
import { useGet, useSet, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ChevronRight, Coins } from "lucide-react";
import { useTranslation } from "react-i18next";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { planProImg, planTeamImg } from "./platform-assets.ts";
import { openSettingsBillingPlansDialog$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import {
  billingStatusAsync$,
  creditPurchaseOrigin$,
  startCreditCheckout$,
} from "../../signals/okou-page/billing.ts";
import { orgPlanCapabilitiesFromBilling } from "../../signals/okou-page/org-plan-capabilities.ts";
import { usdWholeFormat$ } from "../../signals/locale-formatters.ts";
import { org$ } from "../../signals/org.ts";
import { refreshSidebarChatThreadLayoutOnRef$ } from "../../signals/chat-page/chat-list-layout.ts";
import { PayAsYouGoDialog } from "./pay-as-you-go-dialog.tsx";
import {
  christmasOfferTreeImg,
  isChristmasOfferActive,
} from "./christmas-offer.ts";
import { ChristmasOfferDialog } from "./christmas-offer-dialog.tsx";

const SIDEBAR_TOP_UP_CREDITS = 5000;
const CREDITS_PER_DOLLAR = 1000;

function nextTierInfo(
  tier: string,
): { tier: "pro" | "team"; img: string } | null {
  if (tier === "limited-free-1") {
    return { tier: "pro", img: planProImg };
  }
  if (tier === "pro") {
    return { tier: "team", img: planTeamImg };
  }
  return null;
}

function SidebarTopUpRow({
  placement,
  preparing,
  amount,
  onContinue,
  onComparePlans,
}: {
  readonly placement: "sidebar" | "page";
  readonly preparing: boolean;
  readonly amount: string;
  readonly onContinue: (newTab: boolean) => void;
  readonly onComparePlans: () => void;
}) {
  const { t } = useTranslation();

  return (
    <PayAsYouGoDialog
      credits={SIDEBAR_TOP_UP_CREDITS}
      onContinue={onContinue}
      onComparePlans={onComparePlans}
      trigger={
        <button
          type="button"
          disabled={preparing}
          className={
            placement === "page"
              ? "group mt-[3px] flex w-full items-center justify-between rounded-[14px] px-3.5 py-2 text-left text-xs font-medium text-nav-copy-muted transition-[background-color,color,box-shadow] duration-150 hover:bg-card hover:text-nav-copy hover:shadow-[0_1px_2px_rgba(35,31,30,0.04)] disabled:opacity-60"
              : "group mt-[3px] flex w-full items-center justify-between rounded-[9px] px-[11px] py-[6px] text-left text-[11.5px] font-medium text-nav-copy-muted transition-[background-color,color,box-shadow] duration-150 hover:bg-card hover:text-nav-copy hover:shadow-[0_1px_2px_rgba(35,31,30,0.04)] disabled:opacity-60"
          }
        >
          <span className="flex min-w-0 items-center gap-1.5">
            <Coins
              aria-hidden="true"
              size={12.5}
              strokeWidth={1.6}
              className="shrink-0 opacity-70 group-hover:opacity-100"
            />
            <span className="truncate">
              {t(
                ($) => {
                  return $.billing.sidebar.topUpFrom;
                },
                { amount },
              )}
            </span>
          </span>
          <ChevronRight
            aria-hidden="true"
            size={12.5}
            strokeWidth={1.6}
            className="shrink-0 opacity-60 transition-transform duration-150 group-hover:translate-x-0.5 group-hover:opacity-100"
          />
        </button>
      }
    />
  );
}

function SidebarChristmasOfferBadge() {
  const { t } = useTranslation();

  return (
    <ChristmasOfferDialog
      trigger={
        <button
          type="button"
          className="relative z-10 inline-flex shrink-0 items-center gap-1 rounded-full bg-primary-50 py-0.5 pr-2 pl-1.5 text-sm leading-none font-medium tabular-nums text-primary-700 transition-colors hover:bg-primary-100 dark:bg-primary-900 dark:text-primary-100 dark:hover:bg-primary-800"
        >
          <img
            src={christmasOfferTreeImg}
            alt=""
            aria-hidden="true"
            width={16}
            height={16}
            decoding="async"
            className="size-3.5 shrink-0 object-contain"
          />
          {t(($) => {
            return $.billing.christmasOffer.badge;
          })}
        </button>
      }
    />
  );
}

function SidebarUpgradeCardSurface({
  placement,
  nextLabel,
  img,
  showChristmasOffer,
  onClick,
}: {
  readonly placement: "sidebar" | "page";
  readonly nextLabel: string;
  readonly img: string;
  readonly showChristmasOffer: boolean;
  readonly onClick: () => void;
}) {
  const { t } = useTranslation();

  return (
    <div
      className={
        placement === "page"
          ? surfaceVariants({
              interactive: true,
              className:
                "relative flex w-full items-center gap-3 px-4 py-3 text-left",
            })
          : surfaceVariants({
              radius: "compact",
              className:
                "relative flex w-full items-center gap-3 p-2.5 text-left",
            })
      }
    >
      <div className="min-w-0 flex-1">
        <div className="flex flex-wrap items-center gap-1.5">
          <button
            type="button"
            onClick={onClick}
            className="text-left text-sm font-medium text-[color:var(--nav-copy,var(--color-foreground))] after:absolute after:inset-0 after:rounded-[inherit] after:content-['']"
          >
            {t(
              ($) => {
                return $.billing.sidebar.getPlan;
              },
              { plan: nextLabel },
            )}
          </button>
          {showChristmasOffer && <SidebarChristmasOfferBadge />}
        </div>
        <p className="mt-0.5 text-[11px] text-nav-copy-muted">
          {t(($) => {
            return $.billing.sidebar.description;
          })}
        </p>
      </div>
      <img
        src={img}
        alt={nextLabel}
        width={56}
        height={56}
        decoding="async"
        className="pointer-events-none h-14 w-14 shrink-0 object-contain -my-3"
      />
    </div>
  );
}

export function SidebarUpgradeCard({
  placement = "sidebar",
}: {
  // On a page the card stands beside full-size surfaces, so it takes their
  // radius, their 16px inset and their hover state.
  readonly placement?: "sidebar" | "page";
}) {
  const refreshLayoutRef = useSet(refreshSidebarChatThreadLayoutOnRef$);
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const orgLoadable = useLastLoadable(org$);
  const billingLoadable = useLastLoadable(billingStatusAsync$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  const [checkoutLoadable, checkout] = useLoadableSet(startCreditCheckout$);
  const creditPurchaseOrigin = useGet(creditPurchaseOrigin$);
  const org = orgLoadable.state === "hasData" ? orgLoadable.data : null;
  const openBillingPlansDialog = useSet(openSettingsBillingPlansDialog$);

  if (org?.role !== "admin") {
    return null;
  }
  const next = nextTierInfo(org.tier);
  if (!next) {
    return null;
  }

  const canTopUp =
    next.tier === "pro" &&
    billingLoadable.state === "hasData" &&
    orgPlanCapabilitiesFromBilling(billingLoadable.data).canBuyCredits;
  const purchaseOrigin = placement === "sidebar" ? "sidebar" : "pwa_me";
  const preparingTopUp =
    checkoutLoadable.state === "loading" ||
    creditPurchaseOrigin === purchaseOrigin;

  const handleClick = () => {
    detach(
      openBillingPlansDialog(
        placement === "sidebar" ? "sidebar_upgrade" : "pwa_me_upgrade",
        pageSignal,
      ),
      Reason.DomCallback,
    );
  };
  const handleTopUpContinue = (newTab: boolean) => {
    detach(
      checkout(
        { credits: SIDEBAR_TOP_UP_CREDITS },
        newTab,
        purchaseOrigin,
        pageSignal,
      ),
      Reason.DomCallback,
    );
  };

  const nextLabel =
    next.tier === "pro"
      ? t(($) => {
          return $.billing.plans.pro.name;
        })
      : t(($) => {
          return $.billing.plans.team.name;
        });

  const showChristmasOffer = next.tier === "pro" && isChristmasOfferActive();
  const topUpAmount = usdWholeFormat.format(
    SIDEBAR_TOP_UP_CREDITS / CREDITS_PER_DOLLAR,
  );
  const trayClassName = canTopUp
    ? placement === "page"
      ? "rounded-[23px] bg-gray-200 p-[3px]"
      : "rounded-[15px] bg-gray-200 p-[3px]"
    : undefined;

  return (
    <div ref={refreshLayoutRef} className={trayClassName}>
      <SidebarUpgradeCardSurface
        placement={placement}
        nextLabel={nextLabel}
        img={next.img}
        showChristmasOffer={showChristmasOffer}
        onClick={handleClick}
      />
      {canTopUp && (
        <SidebarTopUpRow
          placement={placement}
          preparing={preparingTopUp}
          amount={topUpAmount}
          onContinue={handleTopUpContinue}
          onComparePlans={handleClick}
        />
      )}
    </div>
  );
}
