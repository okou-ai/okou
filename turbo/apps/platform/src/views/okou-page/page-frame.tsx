import { PanelTabRow, PanelWindowControls } from "./panel-tab-row.tsx";
import type {
  CSSProperties,
  KeyboardEvent,
  MouseEvent,
  PointerEvent,
  ReactNode,
} from "react";
import { hideAppSkeletonOnContentReadyRef$ } from "../../signals/app-skeleton.ts";
import { useGet, useSet } from "ccstate-react";
import { panelCollapsed$ } from "../../signals/chat-page/panel-location.ts";
import { panelRouter } from "../../signals/route.ts";
import {
  useViewSignal,
  ViewLifetime,
} from "@okouai/ui/components/ui/view-lifetime";
import { cn, Sheet, SheetContent, SheetTitle } from "@okouai/ui";
import { desktopWorkspaceMode$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import {
  macWorkspaceTitlebar$,
  sidebarDrawerOpen$,
  setSidebarDrawerOpen$,
} from "../../signals/okou-page/nav.ts";
import { useTranslation } from "react-i18next";

import {
  CHAT_THREAD_PANEL_DEFAULT_SHARE,
  CHAT_THREAD_PANEL_MIN_THREAD_WIDTH,
  CHAT_THREAD_PANEL_MIN_WIDTH,
  CHAT_THREAD_PANEL_UNIFIED_DEFAULT_SHARE,
  workspacePanelResizing$,
  workspacePanelResizeHandle,
  workspacePanelSnapped$,
  workspacePanelWidth$,
  type WorkspacePanelWidth,
} from "../../signals/chat-page/workspace-panel-layout.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  WorkspaceSidebarHeader,
  WorkspaceSidebarToggle,
} from "./workspace-sidebar.tsx";
import { ResizeSeam } from "./resize-seam.tsx";
import {
  CHAT_LIST_MAX_WIDTH,
  CHAT_LIST_MIN_WIDTH,
  chatListResizeHandle,
  chatListResizing$,
  chatListWidth$,
  storedChatListHidden$,
} from "../../signals/okou-page/unified-chat-workspace.ts";
import { mobileChatViewport$ } from "../../signals/okou-page/pwa-navigation.ts";
import { Collapsible } from "@base-ui/react/collapsible";

import {
  WorkspaceInset,
  SHEET_PANE_LEADING_CORNERS,
  SHEET_PANE_CORNERS,
} from "./workspace-inset.tsx";
import { workspaceResizing$ } from "../../signals/chat-page/workspace-resize.ts";

function sidebarWidthValue(
  width: WorkspacePanelWidth | null,
  unified: boolean,
): string {
  const preferred =
    width === null
      ? unified
        ? `${CHAT_THREAD_PANEL_UNIFIED_DEFAULT_SHARE * 100}%`
        : `${Math.round(CHAT_THREAD_PANEL_DEFAULT_SHARE * 100)}%`
      : width.kind === "percent"
        ? `${width.value}%`
        : `${width.value}px`;
  return `clamp(${CHAT_THREAD_PANEL_MIN_WIDTH}px, ${preferred}, calc(100% - ${CHAT_THREAD_PANEL_MIN_THREAD_WIDTH}px))`;
}

function panelLayout(
  width: WorkspacePanelWidth | null,
  resizing: boolean,
  animateEntry: boolean,
  open: boolean,
  unified: boolean,
): { style: CSSProperties; transition: string } {
  const widthValue = sidebarWidthValue(width, unified);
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

function useResizeHandle(handle: typeof chatListResizeHandle) {
  const signal = useViewSignal();
  const input = useSet(handle.input$);
  return {
    ref: useSet(handle.ref$),
    onPointerDown(event: PointerEvent<HTMLDivElement>) {
      if (!event.isPrimary || event.button !== 0 || signal.aborted) {
        return;
      }
      event.preventDefault();
      detach(
        input(
          event.currentTarget,
          { pointerId: event.pointerId, startX: event.clientX },
          signal,
        ),
        Reason.DomCallback,
      );
    },
    onDoubleClick(event: MouseEvent<HTMLDivElement>) {
      detach(input(event.currentTarget, "reset", signal), Reason.DomCallback);
    },
    onKeyDown(event: KeyboardEvent<HTMLDivElement>) {
      const { key, shiftKey } = event;
      if (
        key !== "ArrowLeft" &&
        key !== "ArrowRight" &&
        key !== "Home" &&
        key !== "End" &&
        key !== "Enter"
      ) {
        return;
      }
      event.preventDefault();
      detach(
        input(
          event.currentTarget,
          key === "Enter" ? "reset" : { key, shiftKey },
          signal,
        ),
        Reason.DomCallback,
      );
    },
  };
}

function RightResizeSeam({
  width,
  resizing,
}: {
  readonly width: WorkspacePanelWidth | null;
  readonly resizing: boolean;
}) {
  const { t } = useTranslation();
  const handle = useResizeHandle(workspacePanelResizeHandle);
  const unified = useGet(desktopWorkspaceMode$);
  const snapped = useGet(workspacePanelSnapped$);

  // Rendered after the panel and placed on its leading edge, so ordinary
  // paint order puts the target above both panes without a z-index. The
  // panel's own border draws the resting line.
  return (
    <ResizeSeam
      {...handle}
      label={t(($) => {
        return $.chat.threadSidebar.resize;
      })}
      valueMin={CHAT_THREAD_PANEL_MIN_WIDTH}
      valueNow={width?.kind === "px" ? width.value : null}
      valueText={width?.kind === "percent" ? `${width.value}%` : undefined}
      resizing={resizing}
      snapped={snapped}
      className={cn(
        "absolute inset-y-0 right-[var(--chat-thread-sidebar-width)] hidden",
        unified ? "min-[838px]:block" : "xl:block",
      )}
    />
  );
}

function LeftResizeSeam() {
  const { t } = useTranslation();
  const width = useGet(chatListWidth$);
  const resizing = useGet(chatListResizing$);
  const handle = useResizeHandle(chatListResizeHandle);
  const hidden = useGet(storedChatListHidden$);
  const unified = useGet(desktopWorkspaceMode$);
  const titlebar = useGet(macWorkspaceTitlebar$);
  return (
    <ResizeSeam
      {...handle}
      label={t(($) => {
        return $.appShell.sidebar.resizeChatList;
      })}
      valueMin={hidden ? 0 : CHAT_LIST_MIN_WIDTH}
      valueMax={CHAT_LIST_MAX_WIDTH}
      valueNow={hidden ? 0 : width}
      resizing={resizing}
      // In flow between the list and the workspace, the divider's own hairline
      // is the line. Its 12px target reaches into the later workspace, so it
      // paints one step above it; shared modal/menu portals still paint above
      // the shell. Collapsed, it drops its hairline so the workspace meets the
      // sheet's own edge, which is then the line, and the list can only grow.
      // It then spans only that edge's straight run: inset by the sheet's
      // corner radius at both ends, its line and target stop where the
      // corners begin to curve.
      className={cn(
        "hidden md:block z-1 group-data-[chat-list=collapsed]/workspace-sheet:cursor-e-resize",
        unified && !titlebar
          ? // Two sheets have a gap instead of a line. The divider rests in
            // the middle of it and spans the straight run of their edges.
            "my-(--radius-2xl) -left-1 group-data-[chat-list=collapsed]/workspace-sheet:left-0"
          : "border-l border-border group-data-[chat-list=collapsed]/workspace-sheet:my-(--radius-2xl) group-data-[chat-list=collapsed]/workspace-sheet:border-l-0",
      )}
    />
  );
}

// Electron combines rectangles in document order, regardless of z-index.
// The later pane's header would reclaim the 6px of the resize handle on
// its side. Exclude that half after the header without changing tab order.
const LEFT_RESIZE_EDGE =
  "mac-window:md:after:pointer-events-none mac-window:md:after:absolute mac-window:md:after:inset-y-0 mac-window:md:after:left-0 mac-window:md:after:w-1.5 mac-window:md:after:[app-region:no-drag] mac-window:md:group-data-[chat-list=collapsed]/workspace-sheet:after:inset-y-(--radius-2xl)";

function Sidebar({
  children,
  split,
  directory,
}: {
  readonly children: ReactNode;
  readonly split: boolean;
  readonly directory: boolean;
}) {
  const { t } = useTranslation();
  const unified = useGet(desktopWorkspaceMode$);
  const open = useGet(sidebarDrawerOpen$);
  const titlebar = useGet(macWorkspaceTitlebar$);
  const setOpen = useSet(setSidebarDrawerOpen$);
  const mobile = useGet(mobileChatViewport$);
  const hidden = useGet(storedChatListHidden$) && !mobile;
  const width = useGet(chatListWidth$);
  const resizing = useGet(workspaceResizing$);
  if (open) {
    return (
      <Sheet open={open} onOpenChange={setOpen}>
        <SheetContent
          data-workspace-sidebar-drawer=""
          side="left"
          className="gap-0 p-0 [&>[data-slot=sheet-close]]:hidden"
          style={{ width }}
        >
          <SheetTitle className="sr-only">
            {t(($) => {
              return $.appShell.sidebar.ariaLabel;
            })}
          </SheetTitle>
          {children}
        </SheetContent>
      </Sheet>
    );
  }
  return (
    <Collapsible.Root
      open={!hidden}
      className={cn(
        "min-h-0 shrink-0",
        unified && "relative",
        directory ? "flex max-md:flex-1" : "hidden",
        unified && split ? "workspace-wide:flex" : "md:flex",
      )}
    >
      {/* Keep the toggle outside the moving panes, even mid-transition.
          On Mac the entire titlebar stays put. */}
      {titlebar ? (
        <WorkspaceSidebarHeader pinned hidden={hidden} />
      ) : unified ? (
        <WorkspaceSidebarToggle
          hidden={hidden}
          className={cn(
            // The resize seam crosses this target while the sidebar folds.
            "absolute left-2 top-3 z-2 mac-window:[app-region:no-drag]",
            // Sharing and other replacement headers omit the reveal controls.
            hidden &&
              "hidden group-has-[[data-sidebar-reveal]]/workspace-sheet:inline-flex",
          )}
        />
      ) : null}
      <Collapsible.Panel
        render={(props, state) => {
          return (
            <div
              {...props}
              data-sidebar-layout-owner="chat-list"
              data-sidebar-layout-resizing={resizing ? "true" : undefined}
              data-sidebar-layout-starting={
                state.transitionStatus === "starting" ? "" : undefined
              }
            />
          );
        }}
        inert={hidden}
        className={cn(
          "flex overflow-hidden w-full md:w-[var(--chat-list-width)] md:data-[starting-style]:w-0 md:data-[ending-style]:w-0",
          // Keep the full-width list against the moving seam. Base UI resets
          // justify-content for a frame when reopening mid-transition.
          titlebar && "flex-row-reverse",
          resizing
            ? "transition-none"
            : "motion-safe:transition-[width] motion-safe:duration-200 motion-safe:ease-out",
        )}
        style={
          {
            // Leave room for the composer, panel and 1px divider before
            // resorting to the transient drawer.
            "--chat-list-width": unified
              ? `min(${String(width)}px, calc(100vw - ${split ? 839 : 439}px))`
              : `${String(width)}px`,
          } as CSSProperties
        }
      >
        {children}
      </Collapsible.Panel>
      <LeftResizeSeam />
    </Collapsible.Root>
  );
}

export interface WorkspacePanel {
  readonly content: ReactNode;
  readonly open: boolean;
  readonly animateEntry?: boolean;
  readonly fullscreen?: boolean;
}

interface FrameProps {
  readonly children: ReactNode;
  readonly header: ReactNode;
  readonly footer: ReactNode;
  readonly directoryRoot: boolean;
  readonly pwaNavigation: boolean;
  readonly sidebar?: ReactNode;
  readonly panel: WorkspacePanel;
}

// CSS owns layout, including the first paint. Keep the two breakpoints
// aligned with threadPanelSplitQuery$ for scroll restoration and selection.
function paneClasses(open: boolean, unified: boolean, titlebar: boolean) {
  // macOS clips the window. A second set of corners would expose the
  // workspace background at the edges, especially in full screen.
  const framed = !titlebar;
  // Beside the workspace sidebar the conversation is a sheet of its own.
  const separate = framed && unified;
  // The canvas spans both panes, so 100vw - 100cqw is the live sidebar width.
  // Only the leading header needs to clear the Mac buttons as the list folds.
  const canvas = cn(
    separate ? "md:rounded-2xl" : framed && SHEET_PANE_CORNERS,
    titlebar && "@container/workspace",
  );
  const frame = cn(canvas, separate && "md:border md:border-border");
  const panelCorners =
    framed &&
    (unified
      ? "md:rounded-r-2xl md:max-[838px]:rounded-l-2xl"
      : "md:rounded-2xl xl:rounded-l-none");
  if (!open) {
    return {
      frame,
      chat: canvas,
      panel: cn(panelCorners, "pointer-events-none w-0 flex-none basis-0"),
    };
  }
  return {
    frame,
    chat: cn(
      separate ? "md:rounded-l-2xl" : framed && SHEET_PANE_LEADING_CORNERS,
      unified
        ? "hidden min-[838px]:flex min-[838px]:basis-0"
        : "hidden xl:flex xl:basis-0",
    ),
    panel: cn(
      panelCorners,
      unified
        ? "flex-1 basis-0 min-[838px]:w-[var(--chat-thread-sidebar-width)] min-[838px]:flex-none min-[838px]:basis-[var(--chat-thread-sidebar-width)] min-[838px]:border-l min-[838px]:border-border"
        : "flex-1 basis-0 xl:w-[var(--chat-thread-sidebar-width)] xl:flex-none xl:basis-[var(--chat-thread-sidebar-width)] xl:border-l xl:border-border",
      // When the panel replaces the chat, keep its toolbar below the
      // window buttons. Otherwise only the leading chat needs the inset.
      titlebar &&
        "[--mac-controls-overlap:0px] [--mac-workspace-start:0px] max-[838px]:pt-(--sat)",
    ),
  };
}

function PanelContent({
  children,
  showTabs,
}: {
  readonly children: ReactNode;
  readonly showTabs: boolean;
}) {
  const unified = useGet(desktopWorkspaceMode$);
  if (!unified) {
    return children;
  }
  return (
    <div className="group/panel-frame relative flex min-h-0 min-w-0 flex-1 flex-col">
      {showTabs && <PanelTabRow />}
      {/* Under a tab row, a tool's header holds 32px controls, 4px around
          them and its divider. */}
      <div className="flex min-h-0 min-w-0 flex-1 flex-col group-has-[[data-panel-tab-row]]/panel-frame:[--panel-header-height:2.5625rem]">
        {children}
      </div>
      {showTabs && <PanelWindowControls />}
    </div>
  );
}

function SplitPane({
  children,
  header,
  pwaNavigation,
  sidebar,
  panel,
}: FrameProps) {
  const unified = useGet(desktopWorkspaceMode$);
  const titlebar = useGet(macWorkspaceTitlebar$);
  const panelSignal = panelRouter.useSignal();
  const ready = useSet(hideAppSkeletonOnContentReadyRef$);
  const collapsed = useGet(panelCollapsed$);
  const open = panel.open && !collapsed;
  const showTabs = unified && open;
  const panes = paneClasses(open, unified, titlebar);
  const { animateEntry = true, fullscreen } = panel;
  const width = useGet(workspacePanelWidth$);
  const resizing = useGet(workspacePanelResizing$);
  const workspaceResizing = useGet(workspaceResizing$);
  const { style, transition } = panelLayout(
    width,
    workspaceResizing,
    animateEntry,
    open,
    unified,
  );

  return (
    <div
      // Keep both canvas paints outside cn() so neither displaces the other.
      className={`flex max-md:group-data-[directory]/workspace-sheet:hidden min-h-0 min-w-0 flex-1 flex-col bg-workspace-canvas bg-workspace-canvas-image bg-[length:100%_100%] ${panes.frame}`}
      style={style}
    >
      {header}
      <div
        className={cn(
          "relative flex min-h-0 min-w-0 flex-1",
          !pwaNavigation && Boolean(sidebar) && LEFT_RESIZE_EDGE,
        )}
      >
        <WorkspaceInset surface="transparent" className={panes.chat}>
          {children}
        </WorkspaceInset>
        <div
          data-testid="chat-thread-sidebar-pane"
          data-sidebar-layout-owner="panel"
          tabIndex={showTabs ? -1 : undefined}
          data-sidebar-layout-resizing={workspaceResizing ? "true" : undefined}
          className={cn(
            // Stretch every panel across the slot, even when its contents are short.
            "min-h-0 min-w-0 flex-col overflow-hidden",
            collapsed ? "hidden" : "flex",
            pwaNavigation && !fullscreen && "[--okou-safe-b:0px]",
            transition,
            panes.panel,
          )}
          hidden={collapsed}
          inert={collapsed}
          aria-hidden={!open}
        >
          {open && panelSignal && <span ref={ready} hidden />}
          {panelSignal && (
            <PanelContent showTabs={showTabs}>
              {/* The tabs belong to the workspace. Only the tool changes lifetime. */}
              <ViewLifetime value={panelSignal}>{panel.content}</ViewLifetime>
            </PanelContent>
          )}
        </div>
        {open && <RightResizeSeam width={width} resizing={resizing} />}
      </div>
    </div>
  );
}

// Keep the same main slot across viewport changes so rotation preserves the
// transcript's scroll anchor. Fixed panels must still compete inside #root.
export function PageFrame(props: FrameProps) {
  const { sidebar, panel, pwaNavigation, header, footer } = props;
  const hidden = useGet(storedChatListHidden$);
  const unified = useGet(desktopWorkspaceMode$);
  const panelHidden = useGet(panelCollapsed$);
  const titlebar = useGet(macWorkspaceTitlebar$);
  const drawerOpen = useGet(sidebarDrawerOpen$);
  const collapsed = hidden || drawerOpen;
  const hasLeft = (!pwaNavigation || props.directoryRoot) && Boolean(sidebar);
  const split = panel.open && !panelHidden;
  const directory = props.directoryRoot && !split;
  return (
    <div
      data-slot="workspace-sheet"
      data-directory={directory || undefined}
      data-chat-list={hasLeft && !collapsed ? "expanded" : "collapsed"}
      className={cn(
        !titlebar && [
          "md:my-2 md:mr-2",
          unified ? "md:ml-2" : "md:rounded-2xl md:border md:border-border",
        ],
        // Every pane's header lines up with the 48px title bar.
        titlebar && "[--panel-header-height:3rem]",
        // A 32px toggle, 4px gap and 64px create menu stay outside the clipped list.
        // Offset the drag region itself so Electron doesn't swallow their clicks.
        titlebar &&
          "[--mac-controls-overlap:max(0.5rem,calc(max(0.75rem,env(titlebar-area-x,0px))+6.25rem+100cqw-100vw))]",
        // The drawer has no pinned header. Its reveal button needs the native inset.
        titlebar &&
          split &&
          "max-workspace-wide:[--mac-controls-overlap:0px] max-workspace-wide:[--mac-workspace-start:env(titlebar-area-x,0px)]",
        "group/workspace-sheet flex min-h-0 min-w-0 flex-1 flex-col md:flex-row md:has-[[data-sidebar-layout-owner=chat-list]]:overflow-clip",
      )}
    >
      {pwaNavigation && header}
      {hasLeft && (
        <Sidebar split={split} directory={directory}>
          {sidebar}
        </Sidebar>
      )}
      <SplitPane {...props} header={!pwaNavigation && header} />
      {footer}
    </div>
  );
}
