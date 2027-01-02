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
 * `title` is the page-level tab: every label is set as the page's title, the
 * active one in full ink and the rest receding, with no fill, rule or icon. It
 * is for the one tab line that says what a page is; a line under it that only
 * narrows the content keeps `plain`, so the two levels never share a shape.
 * Selection changes only colour, so choosing a tab never shifts the line.
 */
type TabsVariant = "default" | "plain" | "title";

/**
 * The indicator is one element that travels between tabs, so choosing a tab
 * slides the selection to it instead of cutting it from one tab to the next.
 * Base UI measures the active tab into `--active-tab-*`; the indicator only
 * moves (`translate`) and resizes (`width`), and sits under the labels in the
 * list's own stacking context. Reduced motion drops the transition.
 */
const INDICATOR_BASE =
  "pointer-events-none absolute left-0 -z-10 w-(--active-tab-width) translate-x-(--active-tab-left) motion-safe:transition-[translate,width] motion-safe:duration-300 motion-safe:ease-[cubic-bezier(0.32,0.72,0,1)]";
const INDICATOR: Record<Exclude<TabsVariant, "title">, string> = {
  default:
    "top-(--active-tab-top) h-(--active-tab-height) rounded-md bg-segment-selected shadow-segment-selected",
  plain:
    "top-(--active-tab-top) h-(--active-tab-height) rounded-md bg-state-selected",
};

const TabsList = React.forwardRef<
  HTMLDivElement,
  TabsPrimitive.List.Props & {
    variant?: TabsVariant;
    /**
     * Slide one selection between the tabs instead of filling the active tab.
     * A `title` tab has no fill to slide.
     */
    indicator?: boolean;
  }
>(({ className, variant = "default", indicator, children, ...props }, ref) => {
  const sliding = indicator === true && variant !== "title";
  return (
    <TabsPrimitive.List
      ref={ref}
      data-slot="tabs-list"
      data-variant={variant}
      data-indicator={sliding ? "true" : "false"}
      className={cn(
        // Geometry is shared with SegmentControl: the two patterns differ in
        // semantics (navigating panels vs picking a value), not in looks, and
        // letting them drift is what left the product with two skins.
        "group/tabs-list inline-flex h-9 items-center justify-center gap-0.5 rounded-lg text-muted-foreground",
        variant === "default" && "bg-segment-track p-0.5",
        variant === "plain" && "p-0",
        variant === "title" && "gap-5 rounded-none p-0",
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
  );
});
TabsList.displayName = "TabsList";

const TabsTrigger = React.forwardRef<HTMLElement, TabsPrimitive.Tab.Props>(
  ({ className, ...props }, ref) => {
    return (
      <TabsPrimitive.Tab
        ref={ref}
        data-slot="tabs-trigger"
        className={cn(
          // Padding stays a plain utility so a caller's own padding replaces it. A
          // variant selector would outrank the caller, for example the space a
          // tab reserves for its close button.
          "inline-flex h-full shrink-0 items-center justify-center gap-1.5 px-3 whitespace-nowrap text-sm font-medium text-muted-foreground outline-none transition-colors data-active:text-foreground disabled:pointer-events-none disabled:opacity-50 focus-visible:ring-2 focus-visible:ring-ring [&_svg]:pointer-events-none [&_svg]:size-4 [&_svg]:shrink-0",
          // Non-title tabs share the rounded pill geometry and hover layer.
          "group-data-[variant=default]/tabs-list:rounded-md group-data-[variant=default]/tabs-list:not-data-active:hover:bg-state-hover group-data-[variant=default]/tabs-list:not-data-active:hover:text-foreground",
          "group-data-[variant=plain]/tabs-list:rounded-md group-data-[variant=plain]/tabs-list:not-data-active:hover:bg-state-hover group-data-[variant=plain]/tabs-list:not-data-active:hover:text-foreground",
          // A title tab has no box to fill: its label sits on the column's
          // edge at the page title's size and weight, and hover only inks it
          // part of the way to the active tab. A resting tab recedes no
          // further than 80% of muted text, which still clears 4.5:1.
          "group-data-[variant=title]/tabs-list:rounded-sm group-data-[variant=title]/tabs-list:px-0 group-data-[variant=title]/tabs-list:text-[17px] group-data-[variant=title]/tabs-list:leading-6 group-data-[variant=title]/tabs-list:font-semibold group-data-[variant=title]/tabs-list:tracking-[-0.01em] group-data-[variant=title]/tabs-list:text-muted-foreground/80 group-data-[variant=title]/tabs-list:duration-200 group-data-[variant=title]/tabs-list:not-data-active:hover:text-foreground/80",
          // Same selected treatment as SegmentControl's `plain` variant, unless
          // the list's indicator draws it or the variant has no fill.
          "group-data-[indicator=false]/tabs-list:group-data-[variant=plain]/tabs-list:data-active:bg-state-selected",
          "group-data-[indicator=false]/tabs-list:group-data-[variant=default]/tabs-list:data-active:bg-segment-selected group-data-[indicator=false]/tabs-list:group-data-[variant=default]/tabs-list:data-active:shadow-segment-selected",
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
