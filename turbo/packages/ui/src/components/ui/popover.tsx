"use client";

import * as React from "react";
import { Button as ButtonPrimitive } from "@base-ui/react/button";
import { Popover as PopoverPrimitive } from "@base-ui/react/popover";
import { Separator as SeparatorPrimitive } from "@base-ui/react/separator";

import { MENU_ROW_HEIGHT_CLASS } from "./menu-row";
import { popupDragBackdropProps } from "./popup-drag-backdrop";
import { anchoredPopupTransitionClassName } from "./popup-motion";
import { cn } from "../../lib/utils";
import { SafeAreaCollisionPadding } from "../../lib/safe-area";

function Popover(props: PopoverPrimitive.Root.Props) {
  return <PopoverPrimitive.Root data-slot="popover" {...props} />;
}

const PopoverTrigger = React.forwardRef<
  HTMLButtonElement,
  PopoverPrimitive.Trigger.Props
>((props, ref) => {
  return (
    <PopoverPrimitive.Trigger
      ref={ref}
      data-slot="popover-trigger"
      {...props}
    />
  );
});
PopoverTrigger.displayName = "PopoverTrigger";

const PopoverClose = React.forwardRef<
  HTMLButtonElement,
  PopoverPrimitive.Close.Props
>((props, ref) => {
  return (
    <PopoverPrimitive.Close ref={ref} data-slot="popover-close" {...props} />
  );
});
PopoverClose.displayName = "PopoverClose";

type PopoverPositionerProps = Pick<
  PopoverPrimitive.Positioner.Props,
  | "align"
  | "anchor"
  | "collisionAvoidance"
  | "collisionPadding"
  | "side"
  | "sideOffset"
>;

type PopoverContentProps = PopoverPrimitive.Popup.Props &
  PopoverPositionerProps & {
    positionerClassName?: string;
    keepMounted?: boolean;
    portalContainer?: PopoverPrimitive.Portal.Props["container"];
  };

const PopoverContent = React.forwardRef<HTMLDivElement, PopoverContentProps>(
  (
    {
      align = "center",
      anchor,
      children,
      className,
      collisionAvoidance,
      collisionPadding,
      positionerClassName,
      portalContainer,
      keepMounted,
      side = "bottom",
      sideOffset = 4,
      ...props
    },
    ref,
  ) => {
    return (
      <PopoverPrimitive.Portal
        container={portalContainer}
        keepMounted={keepMounted}
      >
        <PopoverPrimitive.Backdrop {...popupDragBackdropProps} />
        <SafeAreaCollisionPadding requested={collisionPadding}>
          {(padding) => {
            return (
              <PopoverPrimitive.Positioner
                align={align}
                alignOffset={0}
                anchor={anchor}
                className={positionerClassName}
                collisionAvoidance={collisionAvoidance}
                collisionPadding={padding}
                positionMethod="fixed"
                side={side}
                sideOffset={sideOffset}
              >
                <PopoverPrimitive.Popup
                  ref={ref}
                  data-slot="popover-content"
                  className={cn(
                    anchoredPopupTransitionClassName,
                    "w-72 rounded-xl border border-[hsl(var(--gray-400))] bg-card p-4 text-foreground shadow-[0_10px_15px_-3px_rgba(0,0,0,0.1),0_4px_6px_-2px_rgba(0,0,0,0.05)] outline-none",
                    className,
                  )}
                  {...props}
                >
                  {children}
                </PopoverPrimitive.Popup>
              </PopoverPrimitive.Positioner>
            );
          }}
        </SafeAreaCollisionPadding>
      </PopoverPrimitive.Portal>
    );
  },
);
PopoverContent.displayName = "PopoverContent";

function PopoverHeader({ className, ...props }: React.ComponentProps<"div">) {
  return (
    <div
      data-slot="popover-header"
      className={cn("flex flex-col gap-1 text-sm", className)}
      {...props}
    />
  );
}

function PopoverTitle({ className, ...props }: PopoverPrimitive.Title.Props) {
  return (
    <PopoverPrimitive.Title
      data-slot="popover-title"
      className={cn("font-medium", className)}
      {...props}
    />
  );
}

/**
 * An action row in a popover list. A popover that also hosts fields, a
 * scroller or steps cannot be a `DropdownMenu`, but its rows still draw the
 * menu's row: the shared 36px floor, `rounded-lg px-2`, 16px icons and the
 * `state-hover` fill. Keyboard focus paints that same fill instead of an
 * outline, the way a menu paints its highlighted item, so focus never draws a
 * ring that the list's own scroller would clip. Pair it with `PopoverContent`
 * at `p-1`, the padding `DropdownMenuContent` ships.
 */
const PopoverItem = React.forwardRef<
  HTMLButtonElement,
  Omit<ButtonPrimitive.Props, "className"> & { className?: string }
>(({ className, ...props }, ref) => {
  return (
    <ButtonPrimitive
      ref={ref}
      data-slot="popover-item"
      className={cn(
        "relative flex w-full select-none items-center gap-2 rounded-lg px-2 text-left text-foreground outline-none transition-colors hover:bg-state-hover focus-visible:bg-state-hover data-disabled:pointer-events-none data-disabled:opacity-50 [&_svg]:pointer-events-none [&_svg]:size-4 [&_svg]:shrink-0",
        MENU_ROW_HEIGHT_CLASS,
        className,
      )}
      {...props}
    />
  );
});
PopoverItem.displayName = "PopoverItem";

/** A section heading over popover rows; the `DropdownMenuLabel` rhythm. */
const PopoverLabel = React.forwardRef<
  HTMLDivElement,
  React.ComponentPropsWithoutRef<"div">
>(({ className, ...props }, ref) => {
  return (
    <div
      ref={ref}
      data-slot="popover-label"
      className={cn(
        "px-2 pb-1 pt-1.5 text-xs font-medium text-muted-foreground/80",
        className,
      )}
      {...props}
    />
  );
});
PopoverLabel.displayName = "PopoverLabel";

/**
 * A rule between popover row groups; the `DropdownMenuSeparator` hairline. The
 * `-mx-1` bleeds it to the popup edge through `PopoverContent`'s `p-1`.
 */
const PopoverSeparator = React.forwardRef<
  HTMLDivElement,
  SeparatorPrimitive.Props
>(({ className, ...props }, ref) => {
  return (
    <SeparatorPrimitive
      ref={ref}
      data-slot="popover-separator"
      className={cn(
        "-mx-1 my-1 h-0 border-0 border-t border-t-gray-400",
        className,
      )}
      {...props}
    />
  );
});
PopoverSeparator.displayName = "PopoverSeparator";

export {
  Popover,
  PopoverTrigger,
  PopoverContent,
  PopoverHeader,
  PopoverTitle,
  PopoverClose,
  PopoverItem,
  PopoverLabel,
  PopoverSeparator,
};
