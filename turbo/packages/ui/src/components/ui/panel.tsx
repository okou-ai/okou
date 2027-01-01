import { useRender } from "@base-ui/react/use-render";
import { ArrowLeft, ExternalLink, Maximize, Minimize, X } from "lucide-react";
import type { ComponentProps, ReactNode } from "react";
import { createPortal } from "react-dom";
import { cn } from "../../lib/utils";
import { Button, buttonVariants } from "./button";
import { ScrollArea, ScrollBar } from "./scroll-area";
import { TooltipHint } from "./tooltip";

/** The host owns the split width and divider. Keep the original landmark and ref. */
export function Panel({
  render,
  ref,
  className,
  ...props
}: useRender.ComponentProps<"aside">) {
  return useRender({
    defaultTagName: "aside",
    render,
    ref,
    props: {
      "data-slot": "panel",
      ...props,
      className: cn(
        "flex h-full w-full min-h-0 min-w-0 flex-col bg-background",
        className,
      ),
    },
  });
}

export function PanelHeader({
  render,
  ref,
  className,
  ...props
}: useRender.ComponentProps<"header">) {
  return useRender({
    defaultTagName: "header",
    render,
    ref,
    props: {
      "data-slot": "panel-header",
      ...props,
      className: cn(
        "flex min-h-(--panel-header-height) min-w-0 shrink-0 items-center gap-2 border-b border-border/60 px-4 py-1 mac-window:[app-region:drag] mac-control:[app-region:no-drag]",
        className,
      ),
    },
  });
}

/** Give spare width to the heading so long names truncate before controls do. */
export function PanelHeading({ className, ...props }: ComponentProps<"div">) {
  return (
    <div
      data-slot="panel-heading"
      className={cn("min-w-0 flex-1", className)}
      {...props}
    />
  );
}

export function PanelTitle({
  render,
  ref,
  className,
  ...props
}: useRender.ComponentProps<"h2">) {
  return useRender({
    defaultTagName: "h2",
    render,
    ref,
    props: {
      "data-slot": "panel-title",
      ...props,
      className: cn(
        "min-w-0 truncate text-sm leading-4.5 font-medium",
        className,
      ),
    },
  });
}

export function PanelSubtitle({ className, ...props }: ComponentProps<"div">) {
  return (
    <div
      data-slot="panel-subtitle"
      className={cn(
        "mt-px truncate text-[11px] leading-3.5 text-muted-foreground",
        className,
      )}
      {...props}
    />
  );
}

export function PanelActions({
  className,
  hidden,
  ...props
}: ComponentProps<"div">) {
  return (
    <div
      data-slot="panel-actions"
      hidden={hidden}
      className={cn(
        "flex shrink-0 items-center gap-1",
        hidden && "hidden",
        className,
      )}
      {...props}
    />
  );
}

export function PanelSeparator({ className }: { className?: string }) {
  return (
    <span
      role="separator"
      aria-orientation="vertical"
      className={cn("mx-0.5 h-5 w-px shrink-0 bg-divider/70", className)}
    />
  );
}

/** The owning view supplies only the actions it can perform. */
export function PanelControls({
  splitView,
  fullscreen,
  openWindow,
  close,
}: {
  splitView?: ReactNode;
  fullscreen?: ReactNode;
  openWindow?: ReactNode;
  close: ReactNode;
}) {
  return (
    <div
      data-slot="panel-controls"
      className="flex shrink-0 items-center gap-1"
    >
      {splitView}
      {fullscreen}
      {openWindow}
      {close}
    </div>
  );
}

/** Move a tool's control into the host's fixed controls, or keep it inline. */
export function PanelControlPortal({
  container,
  children,
}: {
  container: HTMLElement | null;
  children: ReactNode;
}) {
  return container ? createPortal(children, container) : children;
}

type ControlProps = Omit<
  ComponentProps<typeof Button>,
  "children" | "size" | "variant" | "showTooltip" | "tooltipSide" | "type"
> & {
  "aria-label": string;
  showTooltip?: boolean;
};

export function PanelAction({
  children,
  showTooltip = true,
  ...props
}: ControlProps & { children: ReactNode }) {
  return (
    <Button
      data-slot="panel-action"
      type="button"
      variant="quiet"
      size="icon-sm"
      showTooltip={showTooltip}
      tooltipSide="bottom"
      {...props}
    >
      {children}
    </Button>
  );
}

export function PanelBack(props: ControlProps) {
  return (
    <PanelAction data-slot="panel-back" {...props}>
      <ArrowLeft size={16} />
    </PanelAction>
  );
}

/** Keep native navigation (including modified clicks) on link-based back actions. */
export function PanelBackLink({
  render,
  ref,
  className,
  children,
  ...props
}: useRender.ComponentProps<"a">) {
  return useRender({
    defaultTagName: "a",
    render,
    ref,
    props: {
      "data-slot": "panel-back",
      ...props,
      className: buttonVariants({ variant: "quiet", size: "sm", className }),
      children: (
        <>
          <ArrowLeft size={16} />
          {children}
        </>
      ),
    },
  });
}

export function PanelFullscreen({
  fullscreen,
  ...props
}: ControlProps & { fullscreen: boolean }) {
  return (
    <PanelAction {...props} data-slot="panel-fullscreen">
      {fullscreen ? <Minimize size={16} /> : <Maximize size={16} />}
    </PanelAction>
  );
}

export function PanelOpenWindow(
  props: { "aria-label": string } & (
    { href: string } | { onClick: () => void }
  ),
) {
  if ("href" in props) {
    const { href, ...link } = props;
    return (
      <TooltipHint
        side="bottom"
        render={
          <a
            data-slot="panel-open-window"
            {...link}
            href={href}
            target="_blank"
            rel="noopener noreferrer"
            className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
          >
            <ExternalLink size={16} />
          </a>
        }
      >
        {props["aria-label"]}
      </TooltipHint>
    );
  }
  return (
    <PanelAction data-slot="panel-open-window" {...props}>
      <ExternalLink size={16} />
    </PanelAction>
  );
}

export function PanelClose(props: ControlProps) {
  return (
    <PanelAction data-slot="panel-close" {...props}>
      <X size={16} />
    </PanelAction>
  );
}

/** Refs and scroll handlers target the viewport. Viewers own their own scrolling. */
export function PanelBody({
  scrollable = true,
  focusable = false,
  className,
  contentClassName,
  children,
  ...props
}: Omit<ComponentProps<"div">, "tabIndex"> & {
  scrollable?: boolean;
  focusable?: false | "native";
  contentClassName?: string;
}) {
  const layout = "min-h-0 min-w-0 flex-1";
  if (!scrollable) {
    return (
      <div
        data-slot="panel-body"
        className={cn(layout, "overflow-hidden", className)}
        {...props}
      >
        {children}
      </div>
    );
  }
  return (
    <ScrollArea.Root className={layout}>
      <ScrollArea.Viewport
        {...props}
        focusable={focusable}
        className={cn("absolute inset-0", className)}
      >
        <ScrollArea.Content
          data-slot="panel-body"
          className={cn("min-h-full", contentClassName)}
          style={{ minWidth: 0 }}
        >
          {children}
        </ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar />
    </ScrollArea.Root>
  );
}

export function PanelFooter({ className, ...props }: ComponentProps<"footer">) {
  return (
    <footer
      data-slot="panel-footer"
      className={cn("shrink-0", className)}
      {...props}
    />
  );
}
