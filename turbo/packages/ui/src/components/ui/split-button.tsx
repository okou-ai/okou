"use client";

import * as React from "react";
import { ChevronDown } from "lucide-react";

import { cn } from "../../lib/utils";
import { Button, type ButtonProps } from "./button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
} from "./dropdown-menu";

export interface SplitButtonProps extends Pick<
  ButtonProps,
  "children" | "disabled" | "onClick" | "pending"
> {
  /** `default` for the one commit on a surface, such as a card or a dialog.
   * `neutral` when the pair sits beside a stronger action. */
  variant?: "default" | "neutral";
  /** Names the half that opens the menu. */
  menuLabel: string;
  /** The alternatives, as `DropdownMenuItem`s. */
  menu: React.ReactNode;
  /** Lays out the joined pair, never one half of it. */
  className?: string;
}

/**
 * One action with its less common alternatives behind it. The label runs the
 * usual choice in a single press, and every row in the menu is a complete
 * action too: picking one runs it, rather than changing what the label does.
 *
 * Use a Select beside a Button when the choice is a setting the person should
 * see before they commit.
 */
const SplitButton = React.forwardRef<HTMLElement, SplitButtonProps>(
  (
    {
      children,
      className,
      disabled = false,
      menu,
      menuLabel,
      onClick,
      pending = false,
      variant = "default",
    },
    ref,
  ) => {
    // The halves share one outline, so the focused one has to rise above its
    // neighbour or the neighbour cuts through its ring.
    const half = "relative focus-visible:z-10";
    return (
      <div
        data-slot="split-button"
        className={cn(
          "inline-flex shrink-0 items-center",
          // Two filled halves need the surface to show between them. Two
          // outlined halves already have a border there and share it.
          variant === "default" ? "gap-px" : "-space-x-px",
          className,
        )}
      >
        <Button
          ref={ref}
          type="button"
          variant={variant}
          className={cn(half, "min-w-0 rounded-r-none px-3")}
          disabled={disabled}
          pending={pending}
          onClick={onClick}
        >
          {children}
        </Button>
        <DropdownMenu>
          <DropdownMenuTrigger
            disabled={disabled || pending}
            render={
              <Button
                type="button"
                variant={variant}
                size="icon"
                className={cn(half, "w-8 rounded-l-none")}
                aria-label={menuLabel}
                // Picking a row returns focus here just as the action starts.
                focusableWhenDisabled={pending}
              />
            }
          >
            <ChevronDown aria-hidden />
          </DropdownMenuTrigger>
          <DropdownMenuContent
            align="end"
            className="w-72 max-w-(--available-width)"
          >
            {menu}
          </DropdownMenuContent>
        </DropdownMenu>
      </div>
    );
  },
);
SplitButton.displayName = "SplitButton";

export { SplitButton };
