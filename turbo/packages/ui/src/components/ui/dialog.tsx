"use client";

import * as React from "react";
import { Dialog as DialogPrimitive } from "@base-ui/react/dialog";
import { X } from "lucide-react";

import { IconButton } from "./icon-button";
import {
  dialogBackdropAnimationClassName,
  dialogPopupAnimationClassName,
} from "./popup-motion";
import { cn } from "../../lib/utils";

function useDialogActionsRef() {
  return React.useRef<DialogPrimitive.Root.Actions>(null);
}

function Dialog(props: DialogPrimitive.Root.Props) {
  return <DialogPrimitive.Root data-slot="dialog" {...props} />;
}

const DialogTrigger = React.forwardRef<
  HTMLButtonElement,
  DialogPrimitive.Trigger.Props
>((props, ref) => {
  return (
    <DialogPrimitive.Trigger ref={ref} data-slot="dialog-trigger" {...props} />
  );
});
DialogTrigger.displayName = "DialogTrigger";

function DialogPortal(props: DialogPrimitive.Portal.Props) {
  return <DialogPrimitive.Portal data-slot="dialog-portal" {...props} />;
}

const DialogClose = React.forwardRef<
  HTMLButtonElement,
  DialogPrimitive.Close.Props
>((props, ref) => {
  return (
    <DialogPrimitive.Close ref={ref} data-slot="dialog-close" {...props} />
  );
});
DialogClose.displayName = "DialogClose";

const DialogOverlay = React.forwardRef<
  HTMLDivElement,
  DialogPrimitive.Backdrop.Props
>(({ className, ...props }, ref) => {
  return (
    <DialogPrimitive.Backdrop
      ref={ref}
      data-slot="dialog-overlay"
      className={cn(
        dialogBackdropAnimationClassName,
        "fixed inset-0 bg-overlay/45 dark:bg-overlay/55",
        className,
      )}
      {...props}
    />
  );
});
DialogOverlay.displayName = "DialogOverlay";

// These are upper bounds, not requested widths. The popup's w-full fills only
// the safe viewport. Keep rem units and responsive caps when migrating callers.
const dialogMaxWidthClasses = {
  sm: { base: "max-w-sm", sm: "sm:max-w-sm" },
  md: { base: "max-w-md", sm: "sm:max-w-md" },
  lg: { base: "max-w-lg", sm: "sm:max-w-lg" },
  xl: { base: "max-w-xl", sm: "sm:max-w-xl" },
  "2xl": { base: "max-w-2xl", sm: "sm:max-w-2xl" },
  "3xl": { base: "max-w-3xl", sm: "sm:max-w-3xl" },
  "4xl": { base: "max-w-4xl", sm: "sm:max-w-4xl" },
  "5xl": { base: "max-w-5xl", sm: "sm:max-w-5xl" },
  "6xl": { base: "max-w-6xl", sm: "sm:max-w-6xl" },
  "25rem": { base: "max-w-[25rem]", sm: "sm:max-w-[25rem]" },
  "26.5rem": { base: "max-w-[26.5rem]", sm: "sm:max-w-[26.5rem]" },
  420: { base: "max-w-[420px]", sm: "sm:max-w-[420px]" },
  440: { base: "max-w-[440px]", sm: "sm:max-w-[440px]" },
  480: { base: "max-w-[480px]", sm: "sm:max-w-[480px]" },
  560: { base: "max-w-[560px]", sm: "sm:max-w-[560px]" },
  640: { base: "max-w-[640px]", sm: "sm:max-w-[640px]" },
  680: { base: "max-w-[680px]", sm: "sm:max-w-[680px]" },
  720: { base: "max-w-[720px]", sm: "sm:max-w-[720px]" },
  760: { base: "max-w-[760px]", sm: "sm:max-w-[760px]" },
  820: { base: "max-w-[820px]", sm: "sm:max-w-[820px]" },
  860: { base: "max-w-[860px]", sm: "sm:max-w-[860px]" },
  880: { base: "max-w-[880px]", sm: "sm:max-w-[880px]" },
  1120: { base: "max-w-[1120px]", sm: "sm:max-w-[1120px]" },
  1200: { base: "max-w-[1200px]", sm: "sm:max-w-[1200px]" },
  1440: { base: "max-w-[1440px]", sm: "sm:max-w-[1440px]" },
} as const;

const dialogPositionClasses = {
  center: "items-center p-safe-offset-6",
  top: "items-start p-safe-offset-6 pt-[calc(var(--sat,env(safe-area-inset-top,0px))+min(10dvh,4.5rem))]",
} as const;

const dialogHeightClasses = {
  content: "h-auto",
  fill: "h-full",
  440: "h-[440px]",
  600: "h-[600px]",
  688: "h-[688px]",
  720: "h-[720px]",
  760: "h-[760px]",
  800: "h-[800px]",
  1000: "h-[1000px]",
} as const;

interface DialogContentProps extends Omit<
  DialogPrimitive.Popup.Props,
  "className" | "style" | "render"
> {
  /** Keep a stateful embed alive across dismissals. The closed viewport stays hidden. */
  readonly keepMounted?: DialogPrimitive.Portal.Props["keepMounted"];
  readonly closeLabel?: string;
  /** Keep overlays inside a native fullscreen host when one owns the viewer. */
  readonly portalContainer?: DialogPrimitive.Portal.Props["container"];
  /** Styles the inner layout; viewport bounds and vertical scrolling stay owned here. */
  readonly contentClassName?: string;
  /** Maximum width; the available safe viewport may be narrower. */
  readonly maxWidth?: keyof typeof dialogMaxWidthClasses;
  /** Maximum width from the shared sm breakpoint onward. */
  readonly smMaxWidth?: keyof typeof dialogMaxWidthClasses;
  readonly height?: keyof typeof dialogHeightClasses;
  /** Top anchoring keeps search controls stationary as results change height. */
  readonly position?: "center" | "top";
  /** Disable only when a constrained child owns scrolling. */
  readonly scrollable?: boolean;
  readonly mode?: "windowed" | "fullscreen";
  readonly surface?: "card" | "canvas" | "transparent";
  readonly overlayClassName?: string;
  readonly showCloseButton?: boolean;
  /** Stops painting this popup while a dialog opened from it is on top. */
  readonly hideWhenNestedOpen?: boolean;
  /**
   * Plays the entrance. Turn it off only for a dialog that takes over from
   * another one already on screen at the same size behind the same backdrop:
   * that surface is already there, so fading it in from nothing reads as the
   * modal blinking out and back. Closing still animates. Defaults to `true`.
   */
  readonly animateOpen?: boolean;
}

/** Drops the entrance animation only; the exit still plays on close. */
function skippedEntrance(animateOpen: boolean | undefined): string | undefined {
  return animateOpen === false ? "data-open:animate-none" : undefined;
}

const DialogContent = React.forwardRef<HTMLDivElement, DialogContentProps>(
  (
    {
      children,
      contentClassName,
      closeLabel = "Close",
      portalContainer,
      keepMounted,
      maxWidth = "lg",
      smMaxWidth,
      height = "content",
      position = "center",
      scrollable = true,
      mode = "windowed",
      surface = "card",
      overlayClassName,
      showCloseButton = true,
      hideWhenNestedOpen = false,
      animateOpen,
      ...props
    },
    ref,
  ) => {
    return (
      <DialogPortal
        container={portalContainer}
        keepMounted={keepMounted}
        // Keep late-mounted page popovers below the modal. Nested portals stay
        // inside this context, above their owning dialog.
        className="relative z-50"
      >
        <DialogOverlay
          className={cn(overlayClassName, skippedEntrance(animateOpen))}
          forceRender
        />
        <DialogPrimitive.Viewport
          data-slot="dialog-viewport"
          className={cn(
            "fixed inset-x-0 top-0 flex h-[var(--okou-viewport-height,100dvh)] justify-center overflow-hidden",
            mode === "windowed"
              ? dialogPositionClasses[position]
              : "items-center",
          )}
        >
          <DialogPrimitive.Popup
            {...props}
            ref={ref}
            data-slot="dialog-content"
            data-mode={mode}
            // Keep geometry owned here even when props arrive through a spread.
            style={undefined}
            render={undefined}
            className={cn(
              dialogPopupAnimationClassName,
              skippedEntrance(animateOpen),
              "relative flex min-h-0 min-w-0 w-full max-h-full max-w-full flex-col overflow-hidden outline-none contain-layout",
              surface === "card" && "bg-card",
              surface === "canvas" && "bg-background",
              // Base UI marks a popup while its own dialogs are open on top of
              // it. A caller whose nested dialog is the same surface seen
              // closer — a template opened from the gallery that opened it —
              // takes this, so the edges it does not cover stop reading as a
              // second panel behind it. `visibility` rather than opacity, so
              // what is hidden leaves the accessibility tree with it.
              hideWhenNestedOpen && "data-nested-dialog-open:invisible",
              mode === "windowed"
                ? [
                    dialogMaxWidthClasses[maxWidth].base,
                    smMaxWidth !== undefined &&
                      dialogMaxWidthClasses[smMaxWidth].sm,
                    dialogHeightClasses[height],
                    // 16px. A dialog is the largest floating surface in the
                    // product, and at 14px its corners read tighter than the
                    // cards it contains. Anything pinned to this edge derives
                    // its own radius from this one: inner = 16 - its inset.
                    "rounded-2xl",
                    surface === "card" &&
                      "border border-[hsl(var(--gray-400))] shadow-lg",
                    surface === "canvas" &&
                      "shadow-[0_24px_70px_rgba(0,0,0,0.30)]",
                  ]
                : ["h-full w-full rounded-none", "p-safe"],
            )}
          >
            <div className="relative flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden">
              <DialogBody
                data-slot="dialog-inner"
                scrollable={scrollable}
                className={cn(
                  "grid gap-4 p-6",
                  contentClassName,
                  // A caller's clipping utility must not make footer actions
                  // unreachable when the safe viewport constrains the panel.
                  scrollable ? "overflow-y-auto!" : "overflow-hidden!",
                )}
              >
                {children}
              </DialogBody>
              {showCloseButton ? (
                <DialogPrimitive.Close
                  data-slot="dialog-close"
                  render={
                    <IconButton
                      className="absolute top-4 right-4 opacity-70 hover:opacity-100"
                      aria-label={closeLabel}
                    />
                  }
                >
                  <X size={20} className="text-foreground" />
                </DialogPrimitive.Close>
              ) : null}
            </div>
          </DialogPrimitive.Popup>
        </DialogPrimitive.Viewport>
      </DialogPortal>
    );
  },
);
DialogContent.displayName = "DialogContent";

type DialogOpenChange = NonNullable<DialogPrimitive.Root.Props["onOpenChange"]>;
const DialogFlowContext =
  React.createContext<React.RefObject<DialogOpenChange | null> | null>(null);

/** A routed flow keeps one focus trap, popup and backdrop while its step changes. */
function DialogFlow({
  children,
  ...bounds
}: Pick<
  DialogContentProps,
  "children" | "maxWidth" | "height" | "finalFocus"
>) {
  const handler = React.useRef<DialogOpenChange | null>(null);
  return (
    <Dialog
      open
      onOpenChange={(open, details) => {
        return handler.current?.(open, details);
      }}
    >
      <DialogContent
        {...bounds}
        hideWhenNestedOpen
        scrollable={false}
        contentClassName="flex flex-col gap-0 p-0"
      >
        <DialogFlowContext.Provider value={handler}>
          {children}
        </DialogFlowContext.Provider>
      </DialogContent>
    </Dialog>
  );
}

/** The active step owns dismissal, including its existing pending-save guard. */
function DialogStep({
  onOpenChange,
  children,
  ...standalone
}: Pick<DialogContentProps, "children" | "maxWidth" | "finalFocus"> & {
  readonly onOpenChange: DialogOpenChange;
}) {
  const flow = React.useContext(DialogFlowContext);
  React.useImperativeHandle(flow, () => {
    return onOpenChange;
  }, [onOpenChange]);
  if (!flow) {
    return (
      <Dialog open onOpenChange={onOpenChange}>
        <DialogContent
          {...standalone}
          hideWhenNestedOpen
          scrollable={false}
          contentClassName="flex flex-col"
        >
          {children}
        </DialogContent>
      </Dialog>
    );
  }
  return (
    <DialogFlowContext.Provider value={null}>
      <DialogBody
        scrollable={false}
        className="grid gap-4 p-6 flex flex-col overflow-hidden"
      >
        {children}
      </DialogBody>
    </DialogFlowContext.Provider>
  );
}

interface DialogBodyProps extends React.ComponentProps<"div"> {
  /** Disable when a child owns scrolling, such as a plan grid below a header. */
  scrollable?: boolean;
}

function DialogBody({
  className,
  scrollable = true,
  ...props
}: DialogBodyProps) {
  return (
    <div
      data-slot="dialog-body"
      className={cn(
        "min-h-0 min-w-0 flex-1",
        scrollable &&
          "overflow-auto [scrollbar-width:thin] [scrollbar-color:rgba(128,128,128,0.3)_transparent]",
        className,
      )}
      {...props}
    />
  );
}

function DialogHeader({ className, ...props }: React.ComponentProps<"div">) {
  return (
    <div
      data-slot="dialog-header"
      // shadcn/ui v4 spacing. Flex `gap` skips out-of-flow children such as an
      // `sr-only` description; Tailwind v4 `space-y-*` would still leave a
      // margin under the title.
      className={cn("flex flex-col gap-2 text-center sm:text-left", className)}
      {...props}
    />
  );
}

function DialogFooter({ className, ...props }: React.ComponentProps<"div">) {
  return (
    <div
      data-slot="dialog-footer"
      className={cn(
        "flex flex-col-reverse gap-2 sm:flex-row sm:justify-end",
        className,
      )}
      {...props}
    />
  );
}

function DialogTitle({ className, ...props }: DialogPrimitive.Title.Props) {
  return (
    <DialogPrimitive.Title
      data-slot="dialog-title"
      className={cn(
        "text-lg font-semibold leading-none tracking-tight",
        className,
      )}
      {...props}
    />
  );
}

function DialogDescription({
  className,
  ...props
}: DialogPrimitive.Description.Props) {
  return (
    <DialogPrimitive.Description
      data-slot="dialog-description"
      className={cn("text-sm text-muted-foreground", className)}
      {...props}
    />
  );
}

export {
  useDialogActionsRef,
  DialogFlow,
  DialogStep,
  Dialog,
  DialogClose,
  DialogTrigger,
  DialogContent,
  DialogBody,
  DialogHeader,
  DialogFooter,
  DialogTitle,
  DialogDescription,
};
