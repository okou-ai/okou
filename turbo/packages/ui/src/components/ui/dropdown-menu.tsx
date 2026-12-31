"use client";

import * as React from "react";
import { Menu as MenuPrimitive } from "@base-ui/react/menu";
import { Check } from "lucide-react";

import { MENU_ROW_HEIGHT_CLASS } from "./menu-row";
import { popupDragBackdropProps } from "./popup-drag-backdrop";
import { anchoredPopupTransitionClassName } from "./popup-motion";
import { cn } from "../../lib/utils";
import { SafeAreaCollisionPadding } from "../../lib/safe-area";

function DropdownMenu(props: MenuPrimitive.Root.Props) {
  return <MenuPrimitive.Root data-slot="dropdown-menu" {...props} />;
}

// Keep the original trigger (and its payload and focus return) when a
// context click positions the popup away from the button.
function useDropdownMenuAtPointer() {
  const [handle] = React.useState(MenuPrimitive.createHandle);
  const [anchor, setAnchor] =
    React.useState<MenuPrimitive.Positioner.Props["anchor"]>();
  return {
    handle,
    anchor,
    openAt(trigger: HTMLElement, { clientX, clientY }: React.MouseEvent) {
      const point = new DOMRect(clientX, clientY, 0, 0);
      setAnchor({
        getBoundingClientRect() {
          return point;
        },
      });
      handle.open(trigger.id);
    },
    resetAnchor() {
      setAnchor(undefined);
    },
  };
}

function DropdownMenuPortal(props: MenuPrimitive.Portal.Props) {
  return <MenuPrimitive.Portal data-slot="dropdown-menu-portal" {...props} />;
}

const DropdownMenuTrigger = React.forwardRef<
  HTMLButtonElement,
  MenuPrimitive.Trigger.Props
>((props, ref) => {
  return (
    <MenuPrimitive.Trigger
      ref={ref}
      data-slot="dropdown-menu-trigger"
      {...props}
    />
  );
});
DropdownMenuTrigger.displayName = "DropdownMenuTrigger";

function DropdownMenuSub(props: MenuPrimitive.SubmenuRoot.Props) {
  return <MenuPrimitive.SubmenuRoot data-slot="dropdown-menu-sub" {...props} />;
}

type DropdownMenuPositionerProps = Pick<
  MenuPrimitive.Positioner.Props,
  | "align"
  | "alignOffset"
  | "anchor"
  | "collisionAvoidance"
  | "collisionBoundary"
  | "collisionPadding"
  | "disableAnchorTracking"
  | "positionMethod"
  | "side"
  | "sideOffset"
  | "sticky"
>;

type DropdownMenuContentProps = MenuPrimitive.Popup.Props &
  DropdownMenuPositionerProps & {
    /** Keep the popup inside its fullscreen ancestor. */
    localPortal?: boolean;
  };

// Concentric corners: an inner radius must equal the outer radius minus the gap
// between them, or the two arcs cross instead of nesting. This surface is 12px
// with `p-1` (4px), so every row inside it is `rounded-lg` (8px). Keep the three
// values in step when changing any one of them.
const DropdownMenuContent = React.forwardRef<
  HTMLDivElement,
  DropdownMenuContentProps
>(
  (
    {
      align = "start",
      alignOffset = 0,
      anchor,
      children,
      className,
      collisionAvoidance,
      collisionBoundary,
      collisionPadding,
      disableAnchorTracking,
      localPortal,
      positionMethod = "fixed",
      side = "bottom",
      sideOffset = 4,
      sticky,
      ...props
    },
    ref,
  ) => {
    const host = React.useRef<HTMLDivElement>(null);
    const portal = (
      <DropdownMenuPortal container={localPortal ? host : undefined}>
        <MenuPrimitive.Backdrop {...popupDragBackdropProps} />
        <SafeAreaCollisionPadding requested={collisionPadding}>
          {(padding) => {
            return (
              <MenuPrimitive.Positioner
                align={align}
                alignOffset={alignOffset}
                anchor={anchor}
                className="outline-none"
                collisionAvoidance={collisionAvoidance}
                collisionBoundary={collisionBoundary}
                collisionPadding={padding}
                disableAnchorTracking={disableAnchorTracking}
                positionMethod={positionMethod}
                side={side}
                sideOffset={sideOffset}
                sticky={sticky}
              >
                <MenuPrimitive.Popup
                  ref={ref}
                  data-slot="dropdown-menu-content"
                  className={cn(
                    anchoredPopupTransitionClassName,
                    "max-h-[var(--available-height)] min-w-[8rem] overflow-x-hidden overflow-y-auto rounded-xl border border-[hsl(var(--gray-400))] bg-card p-1 text-foreground shadow-lg outline-none dark:shadow-[0_8px_40px_-8px_rgba(0,0,0,0.6)]",
                    className,
                  )}
                  {...props}
                >
                  {children}
                </MenuPrimitive.Popup>
              </MenuPrimitive.Positioner>
            );
          }}
        </SafeAreaCollisionPadding>
      </DropdownMenuPortal>
    );
    return localPortal ? (
      // Keep the portal out of flex layout so opening on mouse down cannot
      // move the trigger out from under the pointer before mouse up.
      <div ref={host} className="absolute">
        {portal}
      </div>
    ) : (
      portal
    );
  },
);
DropdownMenuContent.displayName = "DropdownMenuContent";

const DropdownMenuItem = React.forwardRef<
  HTMLElement,
  MenuPrimitive.Item.Props
>(({ className, ...props }, ref) => {
  return (
    <MenuPrimitive.Item
      ref={ref}
      data-slot="dropdown-menu-item"
      className={cn(
        "relative flex cursor-default select-none items-center gap-2 rounded-lg px-2 outline-none transition-colors hover:bg-state-hover data-highlighted:bg-state-hover data-disabled:pointer-events-none data-disabled:opacity-50 [&_svg]:pointer-events-none [&_svg]:size-4 [&_svg]:shrink-0",
        MENU_ROW_HEIGHT_CLASS,
        className,
      )}
      {...props}
    />
  );
});
DropdownMenuItem.displayName = "DropdownMenuItem";

const DropdownMenuCheckboxItem = React.forwardRef<
  HTMLElement,
  MenuPrimitive.CheckboxItem.Props
>(({ className, ...props }, ref) => {
  return (
    <MenuPrimitive.CheckboxItem
      ref={ref}
      data-slot="dropdown-menu-checkbox-item"
      className={(state) => {
        return cn(
          "relative flex cursor-default select-none items-center gap-2 rounded-lg px-2 outline-none transition-colors hover:bg-state-hover data-highlighted:bg-state-hover data-disabled:pointer-events-none data-disabled:opacity-50 [&_svg]:pointer-events-none [&_svg]:size-4 [&_svg]:shrink-0",
          MENU_ROW_HEIGHT_CLASS,
          typeof className === "function" ? className(state) : className,
        );
      }}
      {...props}
    />
  );
});
DropdownMenuCheckboxItem.displayName = "DropdownMenuCheckboxItem";

const DropdownMenuCheckboxItemIndicator = React.forwardRef<
  HTMLSpanElement,
  MenuPrimitive.CheckboxItemIndicator.Props
>(({ children, className, ...props }, ref) => {
  return (
    <span
      data-slot="dropdown-menu-checkbox-item-indicator"
      className={cn(
        "ml-auto flex size-4 shrink-0 items-center justify-center",
        typeof className === "string" ? className : undefined,
      )}
    >
      <MenuPrimitive.CheckboxItemIndicator
        ref={ref}
        className={typeof className === "function" ? className : undefined}
        {...props}
      >
        {children ?? <Check aria-hidden="true" />}
      </MenuPrimitive.CheckboxItemIndicator>
    </span>
  );
});
DropdownMenuCheckboxItemIndicator.displayName =
  "DropdownMenuCheckboxItemIndicator";

function DropdownMenuGroup(props: MenuPrimitive.Group.Props) {
  return <MenuPrimitive.Group data-slot="dropdown-menu-group" {...props} />;
}

const DropdownMenuLabel = React.forwardRef<
  HTMLDivElement,
  MenuPrimitive.GroupLabel.Props
>(({ className, ...props }, ref) => {
  return (
    <MenuPrimitive.GroupLabel
      ref={ref}
      data-slot="dropdown-menu-label"
      className={cn(
        "px-2 pb-1 pt-1.5 text-xs font-medium text-muted-foreground/80",
        className,
      )}
      {...props}
    />
  );
});
DropdownMenuLabel.displayName = "DropdownMenuLabel";

function DropdownMenuRadioGroup(props: MenuPrimitive.RadioGroup.Props) {
  return (
    <MenuPrimitive.RadioGroup
      data-slot="dropdown-menu-radio-group"
      {...props}
    />
  );
}

const DropdownMenuRadioItem = React.forwardRef<
  HTMLElement,
  MenuPrimitive.RadioItem.Props
>(({ className, ...props }, ref) => {
  return (
    <MenuPrimitive.RadioItem
      ref={ref}
      data-slot="dropdown-menu-radio-item"
      className={cn(
        "relative flex cursor-default select-none items-center gap-2 rounded-lg px-2 outline-none transition-colors hover:bg-state-hover data-highlighted:bg-state-hover data-disabled:pointer-events-none data-disabled:opacity-50 [&_svg]:pointer-events-none [&_svg]:size-4 [&_svg]:shrink-0",
        MENU_ROW_HEIGHT_CLASS,
        className,
      )}
      {...props}
    />
  );
});
DropdownMenuRadioItem.displayName = "DropdownMenuRadioItem";

const DropdownMenuRadioItemIndicator = React.forwardRef<
  HTMLSpanElement,
  MenuPrimitive.RadioItemIndicator.Props
>(({ children, className, ...props }, ref) => {
  return (
    <span
      data-slot="dropdown-menu-radio-item-indicator"
      className={cn(
        "ml-auto flex size-4 shrink-0 items-center justify-center",
        typeof className === "string" ? className : undefined,
      )}
    >
      <MenuPrimitive.RadioItemIndicator
        ref={ref}
        className={typeof className === "function" ? className : undefined}
        {...props}
      >
        {children ?? <Check aria-hidden="true" />}
      </MenuPrimitive.RadioItemIndicator>
    </span>
  );
});
DropdownMenuRadioItemIndicator.displayName = "DropdownMenuRadioItemIndicator";

const DropdownMenuSeparator = React.forwardRef<
  HTMLDivElement,
  MenuPrimitive.Separator.Props
>(({ className, ...props }, ref) => {
  return (
    <MenuPrimitive.Separator
      ref={ref}
      data-slot="dropdown-menu-separator"
      className={cn(
        "-mx-1 my-1 h-0 border-0 border-t border-t-gray-400",
        className,
      )}
      {...props}
    />
  );
});
DropdownMenuSeparator.displayName = "DropdownMenuSeparator";

const DropdownMenuSubTrigger = React.forwardRef<
  HTMLElement,
  MenuPrimitive.SubmenuTrigger.Props
>(({ className, ...props }, ref) => {
  return (
    <MenuPrimitive.SubmenuTrigger
      ref={ref}
      data-slot="dropdown-menu-sub-trigger"
      className={cn(
        "flex cursor-default select-none items-center gap-2 rounded-lg px-2 outline-none hover:bg-state-hover data-highlighted:bg-state-hover data-popup-open:bg-state-hover [&_svg]:pointer-events-none [&_svg]:size-4 [&_svg]:shrink-0",
        MENU_ROW_HEIGHT_CLASS,
        className,
      )}
      {...props}
    />
  );
});
DropdownMenuSubTrigger.displayName = "DropdownMenuSubTrigger";

const DropdownMenuSubContent = React.forwardRef<
  HTMLDivElement,
  DropdownMenuContentProps
>(({ align = "start", alignOffset = -3, side = "right", ...props }, ref) => {
  return (
    <DropdownMenuContent
      ref={ref}
      data-slot="dropdown-menu-sub-content"
      align={align}
      alignOffset={alignOffset}
      side={side}
      sideOffset={0}
      {...props}
    />
  );
});
DropdownMenuSubContent.displayName = "DropdownMenuSubContent";

export {
  DropdownMenu,
  useDropdownMenuAtPointer,
  DropdownMenuPortal,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuGroup,
  DropdownMenuLabel,
  DropdownMenuItem,
  DropdownMenuCheckboxItem,
  DropdownMenuCheckboxItemIndicator,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubTrigger,
  DropdownMenuSubContent,
};
