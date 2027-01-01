import { useGet, useLastResolved, useSet } from "ccstate-react";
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
} from "../../signals/okou-page/sidebar-subscription-entry.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { AccountMenuSubscriptionsPanel } from "./sidebar-subscriptions.tsx";

export function SidebarSubscriptionUsage({
  expanded = false,
}: {
  readonly expanded?: boolean;
}) {
  const { t } = useTranslation();
  const usage = useLastResolved(sidebarSubscriptionUsage$);
  const open = useGet(sidebarSubscriptionOpen$);
  const previewUsage = useSet(previewSidebarSubscriptionUsage$);
  const openUsageDialog = useSet(openSidebarSubscriptionUsageDialog$);
  const viewSignal = useViewSignal();
  if (!usage || usage.rows.length === 0) {
    return null;
  }
  const handleOpenUsage = () => {
    detach(openUsageDialog(viewSignal), Reason.DomCallback);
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
              "relative shrink-0 text-muted-foreground",
              !expanded && "size-11 p-1",
              open && "bg-state-hover",
            )}
          />
        }
      >
        <SubscriptionUsageRing
          rows={usage.rows}
          size={expanded ? "sm" : "md"}
        />
      </PopoverTrigger>
      <PopoverContent
        initialFocus={false}
        side={expanded ? "top" : "right"}
        align="end"
        sideOffset={10}
        className="max-h-[var(--available-height)] w-[240px] overflow-y-auto p-1"
        aria-label={label}
      >
        <AccountMenuSubscriptionsPanel
          loading={false}
          rows={usage.rows}
          resetControl="button"
          onOpenUsage={handleOpenUsage}
        />
      </PopoverContent>
    </Popover>
  );
}
