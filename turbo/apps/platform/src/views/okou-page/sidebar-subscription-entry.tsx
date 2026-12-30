import { useGet, useLastResolved, useSet } from "ccstate-react";
import { Settings } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  Popover,
  PopoverContent,
  PopoverTrigger,
  cn,
} from "@okouai/ui";
import { SubscriptionUsageRing } from "./subscription-usage-ring.tsx";
import { sidebarSubscriptionUsage$ } from "../../signals/okou-page/account-menu-subscriptions.ts";
import {
  sidebarSubscriptionOpen$,
  previewSidebarSubscriptionUsage$,
  openSidebarSubscriptionUsageDialog$,
  openSidebarSubscriptionResetDialog$,
} from "../../signals/okou-page/sidebar-subscription-entry.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { AccountMenuSubscriptionsPanel } from "./sidebar-subscriptions.tsx";

export function SidebarSubscriptionUsage({
  resetPending,
  onOpenSettings,
}: {
  readonly onOpenSettings?: () => void;
  readonly resetPending: boolean;
}) {
  const { t } = useTranslation();
  const usage = useLastResolved(sidebarSubscriptionUsage$);
  const open = useGet(sidebarSubscriptionOpen$);
  const previewUsage = useSet(previewSidebarSubscriptionUsage$);
  const openUsageDialog = useSet(openSidebarSubscriptionUsageDialog$);
  const openResetDialog = useSet(openSidebarSubscriptionResetDialog$);
  const pageSignal = useGet(pageSignal$);
  if (!usage || usage.rows.length === 0) {
    return onOpenSettings ? (
      <Button
        className="order-last text-muted-foreground"
        variant="quiet"
        type="button"
        size="icon"
        showTooltip
        aria-label={t(($) => {
          return $.settings.accountMenu.settings;
        })}
        onClick={onOpenSettings}
      >
        <Settings />
      </Button>
    ) : null;
  }
  const handleOpenUsage = () => {
    detach(openUsageDialog(pageSignal), Reason.DomCallback);
  };
  const label = t(($) => {
    return $.settings.accountMenu.subscriptions.label;
  });

  return (
    <Popover open={open} onOpenChange={previewUsage}>
      <PopoverTrigger
        aria-describedby="sidebar-subscription-ring-summary"
        aria-label={
          usage.lowUsage
            ? t(($) => {
                return $.settings.accountMenu.subscriptions.lowUsage;
              })
            : label
        }
        render={
          <Button
            variant="quiet"
            size="icon"
            className={cn(
              onOpenSettings && "order-last",
              "relative size-11 shrink-0 p-1 text-muted-foreground",
              open && "bg-state-hover",
            )}
          />
        }
      >
        <SubscriptionUsageRing rows={usage.rows} />
      </PopoverTrigger>
      <PopoverContent
        initialFocus={false}
        side={onOpenSettings ? "top" : "right"}
        align="end"
        sideOffset={10}
        className="max-h-[var(--available-height)] w-[240px] overflow-y-auto p-1"
        aria-label={label}
      >
        <AccountMenuSubscriptionsPanel
          loading={false}
          rows={usage.rows}
          resetControl="button"
          resetPending={resetPending}
          onOpenUsage={handleOpenUsage}
          onResetCodexUsage={openResetDialog}
        />
      </PopoverContent>
    </Popover>
  );
}
