import * as React from "react";

import { cn } from "../../lib/utils";
import {
  ButtonBase,
  type ButtonBaseProps,
  type ButtonTooltipOptions,
} from "./button-base";
import { Tooltip, TooltipContent, type TooltipHint } from "./tooltip";

const ICON_BUTTON_CLASS =
  "relative flex size-9 items-center justify-center rounded-lg transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background focus-visible:outline-none pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-1";

const DEFERRED_TOOLTIP_DELAY_MS = 200;

export type IconButtonProps = Omit<
  ButtonBaseProps,
  "showTooltip" | "tooltipFullWidth"
> &
  ButtonTooltipOptions & { "aria-label": string };

export interface DeferredIconButtonProps extends React.ButtonHTMLAttributes<HTMLButtonElement> {
  "aria-label": string;
  tooltipSide?: React.ComponentProps<typeof TooltipHint>["side"];
}

/**
 * Lightweight native icon button for dense grids that mounts its tooltip only
 * after mouse hover or keyboard focus, avoiding idle Base UI trigger overhead.
 */
const DeferredIconButton = React.forwardRef<
  HTMLButtonElement,
  DeferredIconButtonProps
>(
  (
    {
      className,
      children,
      disabled,
      tooltipSide,
      onPointerEnter,
      onPointerLeave,
      onFocus,
      onBlur,
      onClick,
      title: _title,
      type = "button",
      ...props
    },
    ref,
  ) => {
    const [anchor, setAnchor] = React.useState<HTMLButtonElement | null>(null);
    const timerRef = React.useRef<number | null>(null);

    const clearTimer = () => {
      if (timerRef.current !== null) {
        window.clearTimeout(timerRef.current);
        timerRef.current = null;
      }
    };

    React.useEffect(() => {
      return clearTimer;
    }, []);

    React.useEffect(() => {
      if (disabled) {
        clearTimer();
        setAnchor(null);
      }
    }, [disabled]);

    const label = props["aria-label"];

    return (
      <>
        <button
          {...props}
          ref={ref}
          type={type}
          disabled={disabled}
          data-slot="icon-button"
          className={cn(ICON_BUTTON_CLASS, className)}
          onPointerEnter={(event) => {
            onPointerEnter?.(event);
            if (disabled || event.pointerType === "touch") {
              return;
            }
            const target = event.currentTarget;
            clearTimer();
            timerRef.current = window.setTimeout(() => {
              timerRef.current = null;
              if (target.isConnected) {
                setAnchor(target);
              }
            }, DEFERRED_TOOLTIP_DELAY_MS);
          }}
          onPointerLeave={(event) => {
            onPointerLeave?.(event);
            clearTimer();
            setAnchor(null);
          }}
          onFocus={(event) => {
            onFocus?.(event);
            if (!disabled && event.currentTarget.matches(":focus-visible")) {
              clearTimer();
              setAnchor(event.currentTarget);
            }
          }}
          onBlur={(event) => {
            onBlur?.(event);
            clearTimer();
            setAnchor(null);
          }}
          onClick={(event) => {
            clearTimer();
            setAnchor(null);
            onClick?.(event);
          }}
        >
          {children}
        </button>
        {anchor !== null && (
          <Tooltip
            open
            onOpenChange={(open) => {
              if (!open) {
                setAnchor(null);
              }
            }}
          >
            <TooltipContent
              anchor={anchor}
              side={tooltipSide}
              role="tooltip"
              portalContainer={
                anchor.closest<HTMLElement>("[data-base-ui-portal]") ??
                undefined
              }
            >
              <p className="text-xs">{label}</p>
            </TooltipContent>
          </Tooltip>
        )}
      </>
    );
  },
);
DeferredIconButton.displayName = "DeferredIconButton";

/** A neutral square control whose icon and foreground come from its caller. */
const IconButton = React.forwardRef<HTMLElement, IconButtonProps>(
  ({ className, ...props }, ref) => {
    return (
      <ButtonBase
        data-slot="icon-button"
        {...props}
        ref={ref}
        className={cn(ICON_BUTTON_CLASS, className)}
      />
    );
  },
);
IconButton.displayName = "IconButton";

export { DeferredIconButton, IconButton };
