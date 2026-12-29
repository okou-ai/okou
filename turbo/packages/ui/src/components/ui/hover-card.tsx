"use client";

import * as React from "react";
import { PreviewCard as PreviewCardPrimitive } from "@base-ui/react/preview-card";

import { anchoredPopupTransitionClassName } from "./popup-motion";
import { cn } from "../../lib/utils";
import { SafeAreaCollisionPadding } from "../../lib/safe-area";

function HoverCard(props: PreviewCardPrimitive.Root.Props) {
  return <PreviewCardPrimitive.Root data-slot="hover-card" {...props} />;
}

const HoverCardTrigger = React.forwardRef<
  HTMLAnchorElement,
  PreviewCardPrimitive.Trigger.Props
>(({ delay = 240, closeDelay = 180, ...props }, ref) => {
  return (
    <PreviewCardPrimitive.Trigger
      ref={ref}
      data-slot="hover-card-trigger"
      delay={delay}
      closeDelay={closeDelay}
      {...props}
    />
  );
});
HoverCardTrigger.displayName = "HoverCardTrigger";

type HoverCardPositionerProps = Pick<
  PreviewCardPrimitive.Positioner.Props,
  "align" | "anchor" | "side" | "sideOffset"
>;

type HoverCardContentProps = PreviewCardPrimitive.Popup.Props &
  HoverCardPositionerProps;

const HoverCardContent = React.forwardRef<
  HTMLDivElement,
  HoverCardContentProps
>(
  (
    {
      align = "start",
      anchor,
      children,
      className,
      side = "top",
      sideOffset = 8,
      ...props
    },
    ref,
  ) => {
    return (
      <PreviewCardPrimitive.Portal>
        <SafeAreaCollisionPadding requested={undefined}>
          {(padding) => {
            return (
              <PreviewCardPrimitive.Positioner
                align={align}
                alignOffset={0}
                anchor={anchor}
                collisionPadding={padding}
                positionMethod="fixed"
                side={side}
                sideOffset={sideOffset}
              >
                <PreviewCardPrimitive.Popup
                  ref={ref}
                  data-slot="hover-card-content"
                  className={cn(
                    anchoredPopupTransitionClassName,
                    // The light shadow disappears on the dark ground; Dark
                    // uses DropdownMenuContent's deeper shadow.
                    "w-72 rounded-xl border border-[hsl(var(--gray-400))] bg-card text-foreground shadow-[0_10px_15px_-3px_rgba(0,0,0,0.1),0_4px_6px_-2px_rgba(0,0,0,0.05)] outline-none dark:shadow-[0_8px_40px_-8px_rgba(0,0,0,0.6)]",
                    className,
                  )}
                  {...props}
                >
                  {children}
                </PreviewCardPrimitive.Popup>
              </PreviewCardPrimitive.Positioner>
            );
          }}
        </SafeAreaCollisionPadding>
      </PreviewCardPrimitive.Portal>
    );
  },
);
HoverCardContent.displayName = "HoverCardContent";

export { HoverCard, HoverCardTrigger, HoverCardContent };
