"use client";

import * as React from "react";
import { Tabs as TabsPrimitive } from "@base-ui/react/tabs";

import { cn } from "../../lib/utils";

const Tabs = React.forwardRef<HTMLDivElement, TabsPrimitive.Root.Props>(
  ({ className, orientation = "horizontal", ...props }, ref) => {
    return (
      <TabsPrimitive.Root
        ref={ref}
        data-slot="tabs"
        data-orientation={orientation}
        orientation={orientation}
        className={cn(className)}
        {...props}
      />
    );
  },
);
Tabs.displayName = "Tabs";

/**
 * Mirrors `SegmentControl`'s two treatments. `plain` drops the track: tabs sit
 * on the surface that holds them and the active tab takes the shared selected
 * layer instead of a raised fill, which needs a track to lift off.
 *
 * `line` is the page-level tab: a heading-sized label with a short rule under
 * the active one and no fill at all. It is for the one tab line that switches
 * what a page is about; a line under it that only narrows the content keeps
 * `plain`, so the two levels never share a shape.
 */
type TabsVariant = "default" | "plain" | "line";

interface TabsListContextValue {
  readonly variant: TabsVariant;
  /** The selection is drawn once, by the list's indicator, not by each tab. */
  readonly indicator: boolean;
}

const TabsVariantContext = React.createContext<TabsListContextValue>({
  variant: "default",
  indicator: false,
});

/**
 * The indicator is one element that travels between tabs, so choosing a tab
 * slides the selection to it instead of cutting it from one tab to the next.
 * Base UI measures the active tab into `--active-tab-*`; the indicator only
 * moves (`translate`) and resizes (`width`), and sits under the labels in the
 * list's own stacking context. Reduced motion drops the transition.
 */
const INDICATOR_BASE =
  "pointer-events-none absolute left-0 -z-10 w-(--active-tab-width) translate-x-(--active-tab-left) motion-safe:transition-[translate,width] motion-safe:duration-300 motion-safe:ease-[cubic-bezier(0.32,0.72,0,1)]";
const INDICATOR: Record<TabsVariant, string> = {
  default:
    "top-(--active-tab-top) h-(--active-tab-height) rounded-md bg-segment-selected shadow-segment-selected",
  plain:
    "top-(--active-tab-top) h-(--active-tab-height) rounded-md bg-state-selected",
  line: "bottom-0 h-0.5 rounded-full bg-foreground",
};

const TabsList = React.forwardRef<
  HTMLDivElement,
  TabsPrimitive.List.Props & {
    variant?: TabsVariant;
    /**
     * Slide one selection between the tabs instead of filling the active tab.
     * Always on for `line`, whose rule exists only as the indicator.
     */
    indicator?: boolean;
  }
>(({ className, variant = "default", indicator, children, ...props }, ref) => {
  const sliding = variant === "line" || indicator === true;
  return (
    <TabsVariantContext value={{ variant, indicator: sliding }}>
      <TabsPrimitive.List
        ref={ref}
        data-slot="tabs-list"
        className={cn(
          // Geometry is shared with SegmentControl: the two patterns differ in
          // semantics (navigating panels vs picking a value), not in looks, and
          // letting them drift is what left the product with two skins.
          "inline-flex h-9 items-center justify-center gap-0.5 rounded-lg text-muted-foreground",
          variant === "default" && "bg-segment-track p-0.5",
          variant === "plain" && "p-0",
          variant === "line" && "gap-6 rounded-none p-0",
          sliding && "relative isolate",
          className,
        )}
        {...props}
      >
        {sliding && (
          <TabsPrimitive.Indicator
            data-slot="tabs-indicator"
            className={cn(INDICATOR_BASE, INDICATOR[variant])}
          />
        )}
        {children}
      </TabsPrimitive.List>
    </TabsVariantContext>
  );
});
TabsList.displayName = "TabsList";

const TabsTrigger = React.forwardRef<HTMLElement, TabsPrimitive.Tab.Props>(
  ({ className, ...props }, ref) => {
    const { variant, indicator } = React.useContext(TabsVariantContext);
    return (
      <TabsPrimitive.Tab
        ref={ref}
        data-slot="tabs-trigger"
        className={cn(
          "inline-flex h-full shrink-0 items-center justify-center gap-1.5 whitespace-nowrap text-sm font-medium text-muted-foreground outline-none transition-colors data-active:text-foreground disabled:pointer-events-none disabled:opacity-50 focus-visible:ring-2 focus-visible:ring-ring [&_svg]:pointer-events-none [&_svg]:size-4 [&_svg]:shrink-0",
          // A line tab has no box to fill: its label sits on the column's
          // edge, hover only inks it, and it reads one step up from `plain`.
          variant === "line"
            ? "gap-2 rounded-sm px-0 text-base not-data-active:hover:text-foreground [&_svg]:size-[18px]"
            : "rounded-md px-3 not-data-active:hover:bg-state-hover not-data-active:hover:text-foreground",
          // Same selected treatment as SegmentControl's `plain` variant, unless
          // the list's indicator draws it.
          !indicator &&
            (variant === "plain"
              ? "data-active:bg-state-selected"
              : "data-active:bg-segment-selected data-active:shadow-segment-selected"),
          className,
        )}
        {...props}
      />
    );
  },
);
TabsTrigger.displayName = "TabsTrigger";

const TabsContent = React.forwardRef<HTMLDivElement, TabsPrimitive.Panel.Props>(
  ({ className, ...props }, ref) => {
    return (
      <TabsPrimitive.Panel
        ref={ref}
        data-slot="tabs-content"
        className={cn("outline-none", className)}
        {...props}
      />
    );
  },
);
TabsContent.displayName = "TabsContent";

export { Tabs, TabsList, TabsTrigger, TabsContent };
