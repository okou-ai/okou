import { useTranslation } from "react-i18next";
import { ChevronLeft, ChevronRight } from "lucide-react";
import { Button } from "@okouai/ui";
import { cn } from "@okouai/ui/lib/utils";

import { pageRail } from "../../signals/okou-page/rail-travel.ts";
import { RAIL_BOUNDARY_INPUTS } from "./rail-boundary.ts";

/** Page the nearest rail so nested rows move independently. */
export function ComposerRailPager({
  side,
}: {
  readonly side: "back" | "forward";
}) {
  const { t } = useTranslation();
  const Icon = side === "back" ? ChevronLeft : ChevronRight;
  return (
    <Button
      type="button"
      variant="quiet"
      className={cn(
        "absolute top-1/2 z-10 size-7 -translate-y-1/2 rounded-full p-0",
        "border border-border shadow-sm hover:bg-state-hover-overlay",
        "invisible animate-rail-pager-visibility",
        RAIL_BOUNDARY_INPUTS,
        side === "back"
          ? "[--rail-can-travel:var(--rail-can-back,0)]"
          : "[--rail-can-travel:var(--rail-can-forward,0)]",
        "bg-background",
        side === "back" ? "left-0" : "right-0",
        // A capability tray scrolls vertically.
        "in-data-[slot=capability-tray]:hidden",
      )}
      aria-label={t(($) => {
        return side === "back"
          ? $.chat.taskChips.shelf.previousPage
          : $.chat.taskChips.shelf.nextPage;
      })}
      onClick={(event) => {
        const root = event.currentTarget.closest("[data-rail-root]");
        const rail = root?.querySelector<HTMLElement>(":scope > [data-rail]");
        if (!rail) {
          return;
        }
        pageRail(rail, side);
      }}
    >
      <Icon className="size-4" aria-hidden />
    </Button>
  );
}
