"use client";

import { ScrollArea as ScrollAreaPrimitive } from "@base-ui/react/scroll-area";
import type { ComponentProps } from "react";
import { cn } from "../../lib/utils";

function ScrollAreaViewport({
  className,
  ...props
}: ComponentProps<typeof ScrollAreaPrimitive.Viewport>) {
  return (
    <ScrollAreaPrimitive.Viewport
      {...props}
      data-slot="scroll-area-viewport"
      className={(state) => {
        // Draw the inset focus outline only when the viewport is in the
        // keyboard tab order (explicit `tabIndex >= 0`, or Base UI's default
        // `tabIndex={0}` while overflowing). Programmatic-only viewports with
        // `tabIndex={-1}` (such as full-pane chat transcripts and page
        // scrollers) remain pointer-focusable, so a `:focus-visible` outline
        // would flash around the entire pane on click followed by any shortcut.
        const tabbable =
          props.tabIndex !== undefined
            ? props.tabIndex >= 0
            : state.hasOverflowX || state.hasOverflowY;
        return cn(
          "outline-none",
          tabbable &&
            "focus-visible:outline-solid focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-ring",
          typeof className === "function" ? className(state) : className,
        );
      }}
    />
  );
}

export const ScrollArea = {
  Root: ScrollAreaPrimitive.Root,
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
