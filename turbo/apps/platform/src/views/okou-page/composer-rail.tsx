import type { CSSProperties, ReactNode } from "react";
import { cn } from "@okouai/ui/lib/utils";
import { ComposerRailPager } from "./rail-pager.tsx";
import { COMPOSER_RAIL_FADE, RAIL_ROOT_CLASS } from "./rail-boundary.ts";
import { RailViewport } from "./rail-viewport.tsx";

/**
 * A row is a rail, not a set of equal pages. Items pack continuously, so the
 * row always reaches the right edge of the column instead of stopping at a
 * fixed count and leaving the rest of the line empty; whatever does not fit is
 * simply further along, and the pagers move the rail by one visible width.
 *
 * `scroll-pl-14` is the fade's own width, and the two have to stay equal. Snap
 * alignment honours scroll padding, so every rest position leaves a 56px gutter
 * ahead of the leading item: the fade then dissolves only the tail of the item
 * behind it, never the complete one being read. Without it the leading item
 * lands flush at the edge and the mask eats its first 56px and the start of its
 * caption. The back pager lives in that same gutter, so it stops covering art
 * too.
 */
const RAIL = cn(
  "min-w-0 snap-x snap-mandatory overflow-x-auto scroll-smooth",
  "scroll-pl-14",
  "motion-reduce:scroll-auto [scrollbar-width:none] [&::-webkit-scrollbar]:hidden",
  // The capability tray scrolls its choices downward in a window of its own,
  // so there the row is not a scroller: it neither clips nor fades, and the
  // window owns vertical scrolling and the room a focus ring needs.
  "in-data-[slot=capability-tray]:snap-none in-data-[slot=capability-tray]:overflow-visible",
  "in-data-[slot=capability-tray]:[-webkit-mask-image:none] in-data-[slot=capability-tray]:[mask-image:none]",
);
/**
 * The rail owns each item's frame so that snapping and the entry stagger have
 * exactly one owner; an item fills its frame rather than sizing the rail.
 */
const RAIL_ITEM_FRAME = cn(
  "w-(--rail-item-width) shrink-0 snap-start",
  "in-data-[slot=capability-tray]:w-auto in-data-[slot=capability-tray]:snap-align-none",
);
/**
 * On the capability tray the items wrap into rows instead, stretched to fill
 * the tray while its window scrolls downward. A column may shrink to 88% of
 * the shelf's item width before the row drops one: four covers then hold down
 * to a ~1200px window with the sidebar open, where one fewer column would make
 * each row so tall that the next one sinks under the composer's edge.
 */
const RAIL_TRACK = cn(
  "flex w-max items-start gap-3",
  "in-data-[slot=capability-tray]:grid in-data-[slot=capability-tray]:w-full in-data-[slot=capability-tray]:grid-cols-[repeat(auto-fill,minmax(calc(var(--rail-item-width)*0.88),1fr))] in-data-[slot=capability-tray]:gap-y-4",
);
/**
 * Items resolve left to right as the row arrives. The step is capped so a
 * catalog of eighteen still finishes in about a fifth of a second: past the
 * first few the eye reads the row as one movement, not as a queue.
 *
 * The delay is set inline rather than through a utility or a theme token. A
 * `animation-delay` utility loses to the shorthand that `animate-*` compiles
 * to, and a `var()` written into the token resolves against `:root`, where the
 * per-item value does not exist - the token would bake in its own fallback.
 */
export const RAIL_ITEM_ENTER = "motion-safe:animate-composer-rail-item-in";
const RAIL_ITEM_ENTER_STEP_MS = 28;
const RAIL_ITEM_ENTER_CAP = 7;
export function railItemEnterDelay(index: number): string {
  return `${String(Math.min(index, RAIL_ITEM_ENTER_CAP) * RAIL_ITEM_ENTER_STEP_MS)}ms`;
}
/**
 * On the full-page gallery only the covers that open in view stagger in; the
 * rest are simply present. Three rows of four is the first screen at the
 * page's widest, and capping it keeps the entry to a dozen short-lived layers
 * instead of one per cover in a 40-cover catalog (see #57503).
 */
const PAGE_ITEM_ENTER_COUNT = 12;
interface RailGeometryStyle extends CSSProperties {
  readonly "--rail-item-width": string;
}

/**
 * Fixed frames keep media/label changes from altering the shelf's extent.
 * Only its rendered count or frame width requests a new content measurement;
 * reading the real track avoids accumulating fractional gap rounding error.
 * CSS owns intermediate viewport widths during sidebar transitions, while
 * native scrolling remains the offset owner.
 */
export function ComposerRail({
  rail,
  page = false,
  itemWidth,
  items,
}: {
  readonly page?: boolean;
  readonly rail: string;
  /** The frame owns width; its tile fills it rather than choosing another one. */
  readonly itemWidth: number;
  /** The row's items, in order; the rail frames and staggers each one. */
  readonly items: readonly ReactNode[];
}) {
  if (page) {
    return (
      <div
        data-slot="template-page-grid"
        className="grid min-w-0 grid-cols-[repeat(auto-fill,minmax(176px,1fr))] gap-x-3 gap-y-4 @max-sm:grid-cols-2 motion-safe:animate-template-panel-in"
      >
        {items.map((item, index) => {
          const enters = index < PAGE_ITEM_ENTER_COUNT;
          return (
            <div
              key={`page-item-${String(index)}`}
              className={cn("min-w-0", enters && RAIL_ITEM_ENTER)}
              style={
                enters
                  ? { animationDelay: railItemEnterDelay(index) }
                  : undefined
              }
            >
              {item}
            </div>
          );
        })}
      </div>
    );
  }
  const geometry: RailGeometryStyle = {
    "--rail-item-width": `${String(itemWidth)}px`,
  };
  return (
    <div
      className={RAIL_ROOT_CLASS}
      style={geometry}
      data-rail-root=""
      role="group"
    >
      <RailViewport
        contentRevision={JSON.stringify([items.length, itemWidth])}
        data-rail={rail}
        className={cn(RAIL, COMPOSER_RAIL_FADE)}
      >
        <div data-rail-track="" className={RAIL_TRACK}>
          {items.map((item, index) => {
            return (
              <div
                key={`rail-item-${String(index)}`}
                className={cn(RAIL_ITEM_FRAME, RAIL_ITEM_ENTER)}
                style={{ animationDelay: railItemEnterDelay(index) }}
              >
                {item}
              </div>
            );
          })}
        </div>
      </RailViewport>
      <ComposerRailPager side="back" />
      <ComposerRailPager side="forward" />
    </div>
  );
}
