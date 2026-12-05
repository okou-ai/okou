import { surfaceVariants } from "@okouai/ui";
import { useGet, useSet, useLastLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { planProImg, planTeamImg } from "./platform-assets.ts";
import {
  openSettingsBillingPlans$,
  setSettingsDialogOpen$,
} from "../../signals/okou-page/settings/settings-dialog.ts";
import { org$ } from "../../signals/org.ts";
import { refreshSidebarChatThreadLayoutOnRef$ } from "../../signals/chat-page/chat-list-layout.ts";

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
  const org = orgLoadable.state === "hasData" ? orgLoadable.data : null;
  const openBillingPlans = useSet(openSettingsBillingPlans$);
  const openSettings = useSet(setSettingsDialogOpen$);

  if (org?.role !== "admin" || !org.tier) {
    return null;
  }
  const next = nextTierInfo(org.tier);
  if (!next) {
    return null;
  }

  const handleClick = () => {
    openBillingPlans(
      placement === "sidebar" ? "sidebar_upgrade" : "pwa_me_upgrade",
    );
    detach(openSettings(true, pageSignal), Reason.DomCallback);
  };
  const nextLabel =
    next.tier === "pro"
      ? t(($) => {
          return $.billing.plans.pro.name;
        })
      : t(($) => {
          return $.billing.plans.team.name;
        });

  return (
    <button
      ref={refreshLayoutRef}
      type="button"
      onClick={handleClick}
      className={
        placement === "page"
          ? surfaceVariants({
              interactive: true,
              className: "flex w-full items-center gap-3 px-4 py-3 text-left",
            })
          : surfaceVariants({
              radius: "compact",
              className: "flex w-full items-center gap-3 p-2.5 text-left",
            })
      }
    >
      <div className="min-w-0 flex-1">
        <p className="text-sm font-medium text-[color:var(--nav-copy,var(--color-foreground))]">
          {t(
            ($) => {
              return $.billing.sidebar.getPlan;
            },
            { plan: nextLabel },
          )}
        </p>
        <p className="mt-0.5 text-[11px] text-nav-copy-muted">
          {t(($) => {
            return $.billing.sidebar.description;
          })}
        </p>
      </div>
      <img
        src={next.img}
        alt={nextLabel}
        width={56}
        height={56}
        decoding="async"
        className="h-14 w-14 shrink-0 object-contain -my-3"
      />
    </button>
  );
}
