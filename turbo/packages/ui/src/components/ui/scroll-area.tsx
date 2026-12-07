"use client";

import { ScrollArea as ScrollAreaPrimitive } from "@base-ui/react/scroll-area";
import type { ComponentProps } from "react";
import { cn } from "../../lib/utils";

const ROOT_FOCUS_RING_CLASS =
  "after:pointer-events-none after:absolute after:inset-0 after:z-10 after:hidden after:rounded-[inherit] after:ring-2 after:ring-inset after:ring-ring has-[>[data-slot=scroll-area-viewport][data-focus-ring]:not([tabindex='-1']):focus-visible]:after:block";

function ScrollAreaRoot({
  className,
  ...props
}: ComponentProps<typeof ScrollAreaPrimitive.Root>) {
  return (
    <ScrollAreaPrimitive.Root
      {...props}
      data-slot="scroll-area-root"
      className={(state) => {
        return cn(
          // Paint the inset focus ring on an overlay above the viewport so
          // neither WebKit's composited scroll contents (WebKit bug 227061)
          // nor viewport edge masks can cover or clip it. The pseudo-element
          // is only generated while a focus-ring-enabled, tabbable viewport
          // matches `:focus-visible`.
          ROOT_FOCUS_RING_CLASS,
          typeof className === "function" ? className(state) : className,
        );
      }}
    />
  );
}

type ViewportProps = ComponentProps<typeof ScrollAreaPrimitive.Viewport>;

type ScrollAreaViewportProps =
  | (ViewportProps & { readonly focusable?: true })
  | (Omit<ViewportProps, "tabIndex"> & {
      /**
       * `false`: every item inside is itself focusable (links, buttons, tabs).
       * Omits `tabindex` and never shows a container focus ring.
       *
       * `"native"`: non-interactive overflowing content (Markdown tables, code
       * blocks). Omits `tabindex` so pointer clicks and text selection never
       * focus the viewport, while browsers with native keyboard-focusable
       * scrollers (Chrome 132+, Firefox) still allow Tab focus and show the
       * container focus ring.
       */
      readonly focusable: false | "native";
    });

function ScrollAreaViewport({
  className,
  focusable = true,
  ...props
}: ScrollAreaViewportProps) {
  const tabIndex = "tabIndex" in props ? props.tabIndex : undefined;
  const omitTabIndex = focusable !== true;
  const focusRing =
    focusable === "native" ||
    (focusable === true && (tabIndex === undefined || tabIndex >= 0));
  return (
    <ScrollAreaPrimitive.Viewport
      {...props}
      // Base UI always writes a tabIndex for `scrollable-region-focusable`,
      // and any tabindex, including -1, lets a pointer press focus the
      // viewport. An explicit `undefined` takes precedence over that default
      // and omits the attribute.
      {...(omitTabIndex ? { tabIndex: undefined } : {})}
      data-slot="scroll-area-viewport"
      data-focus-ring={focusRing ? "" : undefined}
      className={(state) => {
        return cn(
          "outline-none",
          typeof className === "function" ? className(state) : className,
        );
      }}
    />
  );
}

export const ScrollArea = {
  Root: ScrollAreaRoot,
  Viewport: ScrollAreaViewport,
  Content: ScrollAreaPrimitive.Content,
};

/**
 * shadcn styling with Base UI's official Scroll Area visibility behavior.
 * @see https://base-ui.com/react/components/scroll-area
 */
export function ScrollBar({
  className,
  orientation = "vertical",
  ...props
}: ScrollAreaPrimitive.Scrollbar.Props) {
  return (
    <ScrollAreaPrimitive.Scrollbar
      data-slot="scroll-area-scrollbar"
      data-orientation={orientation}
      orientation={orientation}
      className={cn(
        "flex touch-none p-px select-none",
        "opacity-0 transition-opacity pointer-events-none data-hovering:opacity-100 data-hovering:pointer-events-auto data-scrolling:opacity-100 data-scrolling:duration-0 data-scrolling:pointer-events-auto",
        orientation === "vertical"
          ? "h-full w-2.5 border-l border-l-transparent"
          : "h-2.5 flex-col border-t border-t-transparent",
        className,
      )}
      {...props}
    >
      {/* A span, so the bar can sit in phrasing content such as a Markdown
          `pre` when the caller renders the bar itself as a span. It is a
          flex item of the bar, which blockifies it either way. */}
      <ScrollAreaPrimitive.Thumb
        render={<span />}
        data-slot="scroll-area-thumb"
        className="relative flex-1 rounded-full bg-border"
      />
    </ScrollAreaPrimitive.Scrollbar>
  );
}
