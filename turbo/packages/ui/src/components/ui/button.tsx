import * as React from "react";
import { Button as ButtonPrimitive } from "@base-ui/react/button";
import { cva, type VariantProps } from "class-variance-authority";
import { Loader2 } from "lucide-react";

import { cn } from "../../lib/utils";
import {
  withButtonTooltip,
  buttonBaseClassName,
  type ButtonBaseProps,
  type ButtonTooltipOptions,
} from "./button-base";

const buttonVariants = cva(
  [
    buttonBaseClassName,
    "relative inline-flex items-center justify-center gap-2 whitespace-nowrap ring-offset-background transition-colors focus-visible:outline-none disabled:pointer-events-none disabled:opacity-50 [&_svg]:pointer-events-none [&_svg]:size-4 [&_svg]:shrink-0",
  ],
  {
    variants: {
      variant: {
        default:
          "bg-primary text-primary-foreground hover:bg-primary-hover active:bg-primary-pressed",
        destructive:
          "bg-destructive text-destructive-foreground hover:bg-destructive-hover active:bg-destructive-pressed",
        // Halts something in flight without discarding it -- pausing a run.
        // `destructive` is reserved for deletes, so this takes the lighter
        // Coral stop and reads as an interruption rather than a warning.
        interrupt:
          "bg-interrupt text-interrupt-foreground hover:bg-interrupt-hover active:bg-interrupt-pressed",
        outline:
          "border border-[hsl(var(--gray-400))] bg-background hover:bg-state-hover active:bg-state-pressed text-foreground",
        // The fill is opaque, so its states are overlays. A translucent
        // `bg-state-*` would set `background-color` and replace
        // `bg-control-surface` outright -- which dropped the fill's warm cast
        // on hover and left a neutral grey. Select, ToggleButton and the
        // clickable Card already state their hover this way.
        neutral:
          "border border-control-border bg-control-surface text-foreground [&:hover]:bg-state-hover-overlay [&:active]:bg-state-pressed-overlay",
        secondary:
          "bg-secondary text-secondary-foreground hover:bg-secondary-hover active:bg-secondary-pressed",
        ghost: "text-brand-text hover:bg-state-hover active:bg-state-pressed",
        // Neutral counterpart to `ghost`, for chrome that must not read as an
        // action: toolbar and composer icons, which inherit the muted ramp and
        // only gain weight on hover.
        quiet:
          "text-muted-foreground hover:bg-state-hover hover:text-foreground active:bg-state-pressed",
        link: "text-brand-text underline-offset-4 hover:underline active:text-brand-text/80",
      },
      highlightWhenOpen: {
        true: "aria-expanded:bg-state-hover aria-expanded:text-foreground",
      },
      size: {
        // Expand vertically on coarse pointers via ::before to reach 44px height
        // without altering fine-pointer layout, colliding with ::after overlays,
        // or bleeding horizontally into adjacent buttons in compact rows.
        xs: "h-7 px-2.5 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-2",
        sm: "h-8 px-3 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-1.5",
        default:
          "h-9 px-4 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-1",
        lg: "h-10 px-6 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-0.5",
        "icon-2xs":
          "h-6 w-6 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-2.5",
        "icon-xs":
          "h-7 w-7 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-2",
        "icon-sm":
          "h-8 w-8 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-1.5",
        icon: "h-9 w-9 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-1",
        "icon-lg":
          "h-10 w-10 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-0.5",
      },
      // Icon buttons across the app draw 16px, 18px, or 20px glyphs. The base
      // `[&_svg]:size-4` covers 16px; the other two need an explicit opt-in so
      // callers stop hand-rolling `[&_svg]:size-[18px]` on every toolbar.
      iconSize: {
        sm: "[&_svg]:size-4",
        md: "[&_svg]:size-[18px]",
        lg: "[&_svg]:size-5",
      },
      // `round` is for a button nested in the corner of a large-radius surface
      // or floating over content. Everything else keeps the shared radius.
      shape: {
        default: "",
        round: "rounded-full",
      },
    },
    defaultVariants: {
      variant: "default",
      size: "default",
    },
  },
);

interface StyledButtonProps
  extends
    Omit<ButtonBaseProps, "showTooltip" | "tooltipFullWidth">,
    VariantProps<typeof buttonVariants> {
  /**
   * The action this button started is still running. The label stays in the
   * layout (transparent) so the button keeps its width, a spinner sits on top,
   * and the button stays focusable but inert, so a keyboard user who pressed
   * it is not thrown out of place when it settles.
   */
  pending?: boolean;
}

export type ButtonProps = StyledButtonProps & ButtonTooltipOptions;

const Button = React.forwardRef<HTMLElement, ButtonProps>(
  (
    {
      children,
      className,
      iconSize,
      highlightWhenOpen,
      pending = false,
      shape,
      size,
      variant,
      nativeButton,
      render,
      showTooltip = false,
      tooltipFullWidth = false,
      tooltipSide,
      title: _title,
      ...props
    }: ButtonProps & Pick<ButtonBaseProps, "tooltipFullWidth">,
    ref,
  ) => {
    const buttonProps = pending
      ? {
          ...props,
          disabled: true,
          focusableWhenDisabled: true,
          "aria-busy": true,
          "data-pending": "",
        }
      : props;
    const button = (
      <ButtonPrimitive
        className={cn(
          buttonVariants({
            variant,
            size,
            iconSize,
            shape,
            highlightWhenOpen,
            className,
          }),
          pending && "relative cursor-default",
        )}
        data-slot="button"
        nativeButton={nativeButton}
        ref={ref}
        render={render}
        {...buttonProps}
      >
        {pending ? (
          <>
            {/* The transparent label keeps both its layout and accessible name. */}
            <span className="inline-flex items-center gap-2 opacity-0">
              {children}
            </span>
            <span className="absolute inset-0 flex items-center justify-center">
              <Loader2 className="animate-spin" aria-hidden />
            </span>
          </>
        ) : (
          children
        )}
      </ButtonPrimitive>
    );
    return withButtonTooltip(button, {
      disabled: buttonProps.disabled,
      showTooltip,
      tooltipFullWidth,
      tooltipSide,
      "aria-label": buttonProps["aria-label"],
    });
  },
);
Button.displayName = "Button";

export { Button, buttonVariants };
