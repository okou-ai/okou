"use client";

import * as React from "react";
import { Tooltip as TooltipPrimitive } from "@base-ui/react/tooltip";

import { anchoredPopupTransitionClassName } from "./popup-motion";
import { cn } from "../../lib/utils";
import { SafeAreaCollisionPadding } from "../../lib/safe-area";

function TooltipProvider({
  delay = 0,
  ...props
}: TooltipPrimitive.Provider.Props) {
  return (
    <TooltipPrimitive.Provider
      data-slot="tooltip-provider"
      delay={delay}
      {...props}
    />
  );
}

function Tooltip(props: TooltipPrimitive.Root.Props) {
  return <TooltipPrimitive.Root data-slot="tooltip" {...props} />;
}

const TooltipTrigger = React.forwardRef<
  HTMLButtonElement,
  TooltipPrimitive.Trigger.Props
>((props, ref) => {
  return (
    <TooltipPrimitive.Trigger
      ref={ref}
      data-slot="tooltip-trigger"
      {...props}
    />
  );
});
TooltipTrigger.displayName = "TooltipTrigger";

type TooltipPositionerProps = Pick<
  TooltipPrimitive.Positioner.Props,
  | "anchor"
  | "align"
  | "alignOffset"
  | "collisionPadding"
  | "side"
  | "sideOffset"
>;

type TooltipContentProps = TooltipPrimitive.Popup.Props &
  TooltipPositionerProps & {
    portalContainer?: TooltipPrimitive.Portal.Props["container"];
  };

const TooltipContent = React.forwardRef<HTMLDivElement, TooltipContentProps>(
  (
    {
      anchor,
      align = "center",
      alignOffset = 0,
      children,
      className,
      collisionPadding,
      portalContainer,
      side = "top",
      sideOffset = 4,
      ...props
    },
    ref,
  ) => {
    return (
      <TooltipPrimitive.Portal container={portalContainer}>
        <SafeAreaCollisionPadding requested={collisionPadding}>
          {(padding) => {
            return (
              <TooltipPrimitive.Positioner
                anchor={anchor}
                align={align}
                alignOffset={alignOffset}
                collisionPadding={padding}
                positionMethod="fixed"
                side={side}
                sideOffset={sideOffset}
              >
                <TooltipPrimitive.Popup
                  ref={ref}
                  data-slot="tooltip-content"
                  className={cn(
                    anchoredPopupTransitionClassName,
                    "max-w-xs overflow-hidden rounded-md bg-[var(--tooltip-bg,#1a1a1a)] px-2 py-1 text-xs text-[hsl(var(--on-filled))] data-instant:transition-none",
                    className,
                  )}
                  {...props}
                >
                  {children}
                </TooltipPrimitive.Popup>
              </TooltipPrimitive.Positioner>
            );
          }}
        </SafeAreaCollisionPadding>
      </TooltipPrimitive.Portal>
    );
  },
);
TooltipContent.displayName = "TooltipContent";

type HintPayload = Pick<
  TooltipContentProps,
  "children" | "className" | "role" | "side"
> & { disabled?: boolean };

const SharedTooltipContext = React.createContext<
  TooltipPrimitive.Handle<HintPayload> | undefined
>(undefined);

function SharedTooltipContent({
  disabled,
  ...content
}: HintPayload & Pick<TooltipContentProps, "portalContainer">) {
  const handle = React.useContext(SharedTooltipContext);

  // A trigger disabled while open stops listening for pointer leave and blur.
  React.useLayoutEffect(() => {
    if (disabled) handle?.close();
  }, [disabled, handle]);

  return <TooltipContent {...content} />;
}

// Share the popup within an app. Delay groups still belong to their triggers.
function SharedTooltipProvider({ children }: { children: React.ReactNode }) {
  const [handle] = React.useState(TooltipPrimitive.createHandle<HintPayload>);
  const [portalContainer, setPortalContainer] = React.useState<HTMLElement>();

  return (
    <SharedTooltipContext.Provider value={handle}>
      {children}
      <TooltipPrimitive.Root
        handle={handle}
        onOpenChange={(open, { trigger }) => {
          if (open) {
            // Detached triggers inside a dialog need its stacking context.
            setPortalContainer(
              trigger?.closest<HTMLElement>("[data-base-ui-portal]") ??
                undefined,
            );
          }
        }}
        onOpenChangeComplete={(open) => {
          if (!open) setPortalContainer(undefined);
        }}
      >
        {({ payload }) => {
          return (
            payload && (
              <SharedTooltipContent
                {...payload}
                portalContainer={portalContainer}
              />
            )
          );
        }}
      </TooltipPrimitive.Root>
    </SharedTooltipContext.Provider>
  );
}

function TooltipHint({
  render,
  delay,
  ...payload
}: HintPayload & {
  render: React.ReactElement;
  delay?: number;
}) {
  const handle = React.useContext(SharedTooltipContext);
  const trigger = (
    <TooltipTrigger
      render={render}
      delay={delay}
      disabled={payload.disabled}
      handle={handle}
      payload={payload}
    />
  );
  if (handle) return trigger;

  // Standalone UI consumers don't need to mount an app provider.
  const { disabled, ...content } = payload;
  return (
    <Tooltip disabled={disabled}>
      {trigger}
      <TooltipContent {...content} />
    </Tooltip>
  );
}

export {
  SharedTooltipProvider,
  Tooltip,
  TooltipHint,
  TooltipTrigger,
  TooltipContent,
  TooltipProvider,
};
