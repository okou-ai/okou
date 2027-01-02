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
import {
  sidebarSubscriptionUsage$,
  type AccountMenuSubscriptionUsageRow,
} from "../../signals/okou-page/account-menu-subscriptions.ts";
import {
  sidebarSubscriptionOpen$,
  previewSidebarSubscriptionUsage$,
  openSidebarSubscriptionUsageDialog$,
} from "../../signals/okou-page/sidebar-subscription-entry.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { AccountMenuSubscriptionsPanel } from "./sidebar-subscriptions.tsx";

const EMPTY_USAGE_ROWS: readonly AccountMenuSubscriptionUsageRow[] = [];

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
  const handleOpenUsage = () => {
    detach(openUsageDialog(viewSignal), Reason.DomCallback);
  };
  const ringSize = expanded ? "sm" : "md";
  const buttonClassName = cn(
    "relative shrink-0 text-muted-foreground",
    !expanded && "size-11 p-1",
  );

  if (!usage || usage.rows.length === 0) {
    return (
      <Button
        type="button"
        variant="quiet"
        size="icon"
        showTooltip
        tooltipSide={expanded ? "top" : "right"}
        aria-haspopup="dialog"
        aria-label={t(($) => {
          return $.settings.accountMenu.subscriptions.manage;
        })}
        className={buttonClassName}
        onClick={handleOpenUsage}
      >
        <SubscriptionUsageRing rows={EMPTY_USAGE_ROWS} size={ringSize} />
      </Button>
    );
  }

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
            className={cn(buttonClassName, open && "bg-state-hover")}
          />
        }
      >
        <SubscriptionUsageRing rows={usage.rows} size={ringSize} />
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
