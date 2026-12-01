import type { CSSProperties, ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";

import {
  chatThreadSidebarGeometry,
  chatThreadSidebarDefaultWidth,
  chatThreadSidebarResizing$,
  chatThreadSidebarResizeHandleRef$,
  chatThreadSidebarWidths$,
} from "../../signals/chat-page/chat-thread-sidebar-layout.ts";
import { ResizeSeam } from "./resize-seam.tsx";
import { SHEET_PANE_CORNERS } from "./workspace-inset.tsx";
import { workspaceResizing$ } from "../../signals/chat-page/workspace-resize.ts";

function sidebarWidthValue(width: number | null, key: string): string {
  const geometry = chatThreadSidebarGeometry(key);
  const preferred =
    width === null
      ? `${Math.round(geometry.defaultShare * 100)}%`
      : `${width}px`;
  return `clamp(${geometry.minWidth}px, ${preferred}, calc(100% - ${geometry.minThreadWidth}px))`;
}

function chatThreadSidebarLayout(
  width: number | null,
  resizing: boolean,
  animateEntry: boolean,
  open: boolean,
  widthKey: string,
): { style: CSSProperties; transition: string } {
  const widthValue = sidebarWidthValue(width, widthKey);
  return {
    style: { "--chat-thread-sidebar-width": widthValue } as CSSProperties,
    transition:
      resizing || !animateEntry
        ? "transition-none"
        : cn(
            "transition-[flex-basis,width] motion-reduce:transition-none",
            open ? "duration-[180ms]" : "duration-[240ms]",
          ),
  };
}

function ChatThreadSidebarResizeHandle({
  widthKey,
  width,
  resizing,
}: {
  readonly widthKey: string;
  readonly width: number | null;
  readonly resizing: boolean;
}) {
  const { t } = useTranslation();
  const resizeHandleRef = useSet(chatThreadSidebarResizeHandleRef$);

  // Rendered after the panel and placed on its leading edge, so ordinary
  // paint order puts the target above both panes without a z-index. The
  // panel's own border draws the resting line.
  return (
    <ResizeSeam
      ref={resizeHandleRef}
      label={t(($) => {
        return $.chat.threadSidebar.resize;
      })}
      valueMin={chatThreadSidebarGeometry(widthKey).minWidth}
      valueNow={width}
      resizing={resizing}
      className={cn(
        "absolute inset-y-0 right-[var(--chat-thread-sidebar-width)] hidden",
        widthKey === "whiteboard"
          ? "@min-[1000px]/utility-workspace:block"
          : "xl:block",
      )}
      widthKey={widthKey}
    />
  );
}

function workspaceFrameClassName(workspace: boolean): string {
  const frame = cn(
    "flex flex-1 min-h-0",
    // The shell's sheet owns the margin and hairline; this frame paints the
    // workspace canvas inside it, so it takes the sheet's corners.
    workspace && "min-w-0 flex-col",
    workspace && SHEET_PANE_CORNERS,
    // Positions the divider without a stacking context; fixed surfaces inside
    // still compete in #root.
    !workspace && "relative",
  );
  // Kept outside `cn()`: the class merger reads both background utilities as
  // colours and would drop the fill in favour of the gradient.
  const fill = workspace
    ? "bg-workspace-canvas bg-workspace-canvas-image bg-[length:100%_100%]"
    : "bg-transparent";
  return `${frame} ${fill}`;
}

function sidebarPanelClassName({
  open,
  transition,
  workspace,
  whiteboard,
}: {
  readonly whiteboard: boolean;
  readonly open: boolean;
  readonly transition: string;
  readonly workspace:
    | { readonly pwaNavigation: boolean; readonly fullscreen: boolean }
    | undefined;
}): string {
  return cn(
    "flex min-h-0 min-w-0 overflow-hidden",
    workspace && "md:rounded-2xl xl:rounded-l-none",
    workspace?.pwaNavigation && !workspace.fullscreen && "[--okou-safe-b:0px]",
    transition,
    open
      ? cn(
          "flex-1 basis-0",
          whiteboard
            ? "@min-[1000px]/utility-workspace:w-[var(--chat-thread-sidebar-width)] @min-[1000px]/utility-workspace:flex-none @min-[1000px]/utility-workspace:basis-[var(--chat-thread-sidebar-width)]"
            : "xl:w-[var(--chat-thread-sidebar-width)] xl:flex-none xl:basis-[var(--chat-thread-sidebar-width)]",
        )
      : "pointer-events-none w-0 flex-none basis-0",
    open &&
      (whiteboard
        ? "@min-[1000px]/utility-workspace:border-l @min-[1000px]/utility-workspace:border-border"
        : "xl:border-l xl:border-border"),
  );
}

interface ChatThreadSidebarShellProps {
  readonly children: ReactNode;
  readonly animateEntry: boolean;
  readonly open: boolean;
  readonly sidebar: ReactNode;
  /** Which remembered width this panel takes. */
  readonly widthKey?: string;
  readonly workspace?: {
    readonly header: ReactNode;
    readonly footer: ReactNode;
    readonly pwaNavigation: boolean;
    readonly fullscreen: boolean;
  };
}

export function ChatThreadSidebarShell({
  children,
  animateEntry,
  open,
  sidebar,
  widthKey = "default",
  workspace,
}: ChatThreadSidebarShellProps) {
  // The remembered panel width; each panel kind keeps its own and opens at
  // its own default until resized.
  const width =
    useGet(chatThreadSidebarWidths$)[widthKey] ??
    chatThreadSidebarDefaultWidth(widthKey);
  const resizing = useGet(chatThreadSidebarResizing$);
  const workspaceResizing = useGet(workspaceResizing$);
  const { style, transition } = chatThreadSidebarLayout(
    width,
    workspaceResizing,
    animateEntry,
    open,
    widthKey,
  );

  const handle = open ? (
    <ChatThreadSidebarResizeHandle
      widthKey={widthKey}
      width={width}
      resizing={resizing}
    />
  ) : null;

  const panes = (
    <>
      <div
        className={cn(
          "min-w-0 min-h-0",
          open
            ? cn(
                "hidden flex-1 basis-0",
                widthKey === "whiteboard"
                  ? "@min-[1000px]/utility-workspace:flex"
                  : "xl:flex",
              )
            : "flex flex-1",
        )}
      >
        {children}
      </div>
      <div
        data-testid="chat-thread-sidebar-pane"
        data-sidebar-layout-owner="panel"
        data-sidebar-layout-resizing={workspaceResizing ? "true" : undefined}
        className={sidebarPanelClassName({
          open,
          transition,
          workspace,
          whiteboard: widthKey === "whiteboard",
        })}
        aria-hidden={!open}
      >
        {sidebar}
      </div>
      {handle}
    </>
  );

  const frame = (
    <div
      // The shell frame must not establish a stacking context or containing
      // block: its sidebar's fixed surface needs to compete inside #root.
      className={workspaceFrameClassName(workspace !== undefined)}
      style={style}
    >
      {workspace ? (
        <>
          {workspace.header}
          <div className="@container/utility-workspace relative flex min-h-0 min-w-0 flex-1">
            {panes}
          </div>
          {workspace.footer}
        </>
      ) : (
        panes
      )}
    </div>
  );
  return frame;
}
