"use client";

import * as React from "react";
import { Select as SelectPrimitive } from "@base-ui/react/select";
import { Check, ChevronDown, ChevronUp } from "lucide-react";

import { MENU_ROW_HEIGHT_CLASS } from "./menu-row";
import { anchoredPopupTransitionClassName } from "./popup-motion";
import { cn } from "../../lib/utils";
import { SafeAreaCollisionPadding } from "../../lib/safe-area";

const Select = SelectPrimitive.Root;

function SelectGroup({ className, ...props }: SelectPrimitive.Group.Props) {
  return (
    <SelectPrimitive.Group
      data-slot="select-group"
      className={cn("flex flex-col gap-1", className)}
      {...props}
    />
  );
}

function SelectValue({ className, ...props }: SelectPrimitive.Value.Props) {
  return (
    <SelectPrimitive.Value
      data-slot="select-value"
      className={cn("line-clamp-1 w-full text-left", className)}
      {...props}
    />
  );
}

/** Compact expand indicator. A Button can also contain a full-size leading icon. */
function DropdownChevron({ className }: { readonly className?: string }) {
  return (
    <ChevronDown aria-hidden className={cn("size-3! shrink-0", className)} />
  );
}

interface SelectTriggerProps extends SelectPrimitive.Trigger.Props {
  variant?: "default" | "neutral";
  /** `sm` lines up with `Button size="sm"` and hugs the chosen value. */
  size?: "default" | "sm";
  compactIcon?: boolean;
}

const SelectTrigger = React.forwardRef<HTMLButtonElement, SelectTriggerProps>(
  (
    {
      className,
      children,
      variant = "default",
      size = "default",
      compactIcon,
      ...props
    },
    ref,
  ) => {
    return (
      <SelectPrimitive.Trigger
        ref={ref}
        data-slot="select-trigger"
        className={cn(
          "flex h-9 w-full items-center justify-start gap-2 rounded-lg border border-[hsl(var(--gray-400))] bg-input px-3 py-2 text-sm text-foreground outline-none focus-visible:outline-hidden focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50",
          variant === "neutral" &&
            "border border-control-border bg-control-surface text-foreground [&:hover]:bg-state-hover-overlay",
          size === "sm" && "h-8 w-auto max-w-full py-1 pr-2",
          className,
        )}
        {...props}
      >
        {children}
        <SelectPrimitive.Icon data-slot="select-icon">
          {compactIcon ? (
            <DropdownChevron />
          ) : (
            <ChevronDown className="h-4 w-4 shrink-0 opacity-50" />
          )}
        </SelectPrimitive.Icon>
      </SelectPrimitive.Trigger>
    );
  },
);
SelectTrigger.displayName = "SelectTrigger";

const SelectScrollUpButton = React.forwardRef<
  HTMLDivElement,
  SelectPrimitive.ScrollUpArrow.Props
>(({ className, ...props }, ref) => {
  return (
    <SelectPrimitive.ScrollUpArrow
      ref={ref}
      data-slot="select-scroll-up-button"
      className={cn(
        "sticky top-0 z-10 flex cursor-default items-center justify-center bg-card py-1",
        className,
      )}
      {...props}
    >
      <ChevronUp className="h-4 w-4" />
    </SelectPrimitive.ScrollUpArrow>
  );
});
SelectScrollUpButton.displayName = "SelectScrollUpButton";

const SelectScrollDownButton = React.forwardRef<
  HTMLDivElement,
  SelectPrimitive.ScrollDownArrow.Props
>(({ className, ...props }, ref) => {
  return (
    <SelectPrimitive.ScrollDownArrow
      ref={ref}
      data-slot="select-scroll-down-button"
      className={cn(
        "sticky bottom-0 z-10 flex cursor-default items-center justify-center bg-card py-1",
        className,
      )}
      {...props}
    >
      <ChevronDown className="h-4 w-4" />
    </SelectPrimitive.ScrollDownArrow>
  );
});
SelectScrollDownButton.displayName = "SelectScrollDownButton";

type SelectPositionerProps = Pick<
  SelectPrimitive.Positioner.Props,
  "align" | "side"
>;

type SelectContentProps = SelectPrimitive.Popup.Props & SelectPositionerProps;

const SelectContent = React.forwardRef<HTMLDivElement, SelectContentProps>(
  (
    { align = "center", children, className, side = "bottom", ...props },
    ref,
  ) => {
    return (
      <SelectPrimitive.Portal>
        <SafeAreaCollisionPadding requested={undefined}>
          {(padding) => {
            return (
              <SelectPrimitive.Positioner
                align={align}
                alignItemWithTrigger={false}
                alignOffset={0}
                collisionPadding={padding}
                positionMethod="fixed"
                side={side}
                sideOffset={4}
              >
                <SelectPrimitive.Popup
                  ref={ref}
                  data-slot="select-content"
                  className={cn(
                    anchoredPopupTransitionClassName,
                    "relative max-h-[min(24rem,var(--available-height))] min-w-[max(8rem,var(--anchor-width))] overflow-x-hidden overflow-y-auto rounded-xl border border-[hsl(var(--gray-400))] bg-card text-foreground shadow-[0_10px_15px_-3px_rgba(0,0,0,0.1),0_4px_6px_-2px_rgba(0,0,0,0.05)] outline-none data-[side=none]:data-starting-style:opacity-100 data-[side=none]:data-starting-style:[transform:scale(1)] data-[side=none]:transition-none",
                    className,
                  )}
                  {...props}
                >
                  <SelectScrollUpButton />
                  <SelectPrimitive.List
                    data-slot="select-list"
                    className="flex flex-col gap-1 p-1"
                  >
                    {children}
                  </SelectPrimitive.List>
                  <SelectScrollDownButton />
                </SelectPrimitive.Popup>
              </SelectPrimitive.Positioner>
            );
          }}
        </SafeAreaCollisionPadding>
      </SelectPrimitive.Portal>
    );
  },
);
SelectContent.displayName = "SelectContent";

const SelectLabel = React.forwardRef<
  HTMLDivElement,
  SelectPrimitive.GroupLabel.Props
>(({ className, ...props }, ref) => {
  return (
    <SelectPrimitive.GroupLabel
      ref={ref}
      data-slot="select-label"
      className={cn(
        "px-2 pb-1 pt-1.5 text-xs font-medium text-muted-foreground/80",
        className,
      )}
      {...props}
    />
  );
});
SelectLabel.displayName = "SelectLabel";

const SelectItem = React.forwardRef<HTMLElement, SelectPrimitive.Item.Props>(
  ({ className, children, ...props }, ref) => {
    return (
      <SelectPrimitive.Item
        ref={ref}
        data-slot="select-item"
        className={cn(
          "relative flex w-full cursor-default select-none items-center rounded-lg pl-2 pr-8 outline-none transition-colors hover:bg-state-hover hover:text-accent-foreground data-highlighted:bg-state-hover data-highlighted:text-accent-foreground data-disabled:pointer-events-none data-disabled:opacity-50",
          MENU_ROW_HEIGHT_CLASS,
          className,
        )}
        {...props}
      >
        <SelectPrimitive.ItemText>{children}</SelectPrimitive.ItemText>
        <SelectPrimitive.ItemIndicator
          render={
            <span className="absolute right-2 flex h-3.5 w-3.5 items-center justify-center" />
          }
        >
          <Check className="h-4 w-4" />
        </SelectPrimitive.ItemIndicator>
      </SelectPrimitive.Item>
    );
  },
);
SelectItem.displayName = "SelectItem";

const SelectSeparator = React.forwardRef<
  HTMLDivElement,
  SelectPrimitive.Separator.Props
>(({ className, ...props }, ref) => {
  return (
    <SelectPrimitive.Separator
      ref={ref}
      data-slot="select-separator"
      className={cn(
        "-mx-1 my-1 h-0 border-0 border-t border-t-gray-400",
        className,
      )}
      {...props}
    />
  );
});
SelectSeparator.displayName = "SelectSeparator";

export {
  DropdownChevron,
  Select,
  SelectGroup,
  SelectValue,
  SelectTrigger,
  SelectContent,
  SelectLabel,
  SelectItem,
  SelectSeparator,
  SelectScrollUpButton,
  SelectScrollDownButton,
};
