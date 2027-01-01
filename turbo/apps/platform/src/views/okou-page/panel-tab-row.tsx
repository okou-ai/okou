import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  PanelHeader,
  ScrollArea,
  Tabs,
  TabsList,
  TabsTrigger,
  TooltipHint,
  cn,
  useDropdownMenuAtPointer,
} from "@okouai/ui";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  activatePanelTab$,
  agentStates$,
  closeOtherPanelTabs$,
  panelFullscreen$,
  panelTabs$,
  panelTabState,
} from "../../signals/chat-page/panel-tabs.ts";
import { mountPanelControls$ } from "../../signals/chat-page/panel-controls.ts";
import { chatPanelToggle$ } from "../../signals/chat-page/workspace-panel-shortcut.ts";
import type { PanelTab } from "../../signals/external/panel-tab-store.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { revealViewTab$ } from "../../signals/view-router.ts";
import { TabCloseButton } from "./main-tab-strip.tsx";
import {
  panelTabIcons,
  PanelTabs,
  PanelTabStatus,
  useClosePanelTab,
  usePanelTabName,
} from "./panel-tabs.tsx";
import { WorkspacePanelToggle } from "./workspace-panel-toggle.tsx";

// Computers share one tab, so at most one tab has an agent status.
const AGENT_STATUS_ID = "panel-tab-agent-status";

function Tab({
  tab,
  selected,
}: {
  readonly tab: PanelTab;
  readonly selected: boolean;
}) {
  const { t } = useTranslation();
  const close = useClosePanelTab();
  const closeOthers = useSet(closeOtherPanelTabs$);
  const signal = useViewSignal();
  const reveal = useSet(revealViewTab$);
  const state = panelTabState(tab, useGet(agentStates$));
  const menu = useDropdownMenuAtPointer();
  const Icon = panelTabIcons[tab.icon];
  return (
    <div
      ref={selected ? reveal : undefined}
      className="group/tab relative flex h-full min-w-31 max-w-50 shrink items-center py-1.5"
      onAuxClick={(event) => {
        if (event.button === 1) {
          close(tab.id, event.currentTarget);
        }
      }}
      onContextMenu={(event) => {
        const trigger =
          event.currentTarget.querySelector<HTMLElement>("[data-tab-menu]");
        if (trigger) {
          event.preventDefault();
          menu.openAt(trigger, event);
        }
      }}
    >
      <TooltipHint
        side="bottom"
        render={
          <TabsTrigger
            value={tab.id}
            data-tab-id={tab.id}
            aria-label={tab.title}
            aria-describedby={state && AGENT_STATUS_ID}
            className="w-full min-w-0 justify-start px-2 pr-8 text-[13px] focus-visible:ring-inset"
            onKeyDown={(event) => {
              if (event.key === "Delete") {
                event.preventDefault();
                close(tab.id, event.currentTarget);
              }
            }}
          >
            <span className="relative shrink-0">
              <Icon aria-hidden />
              <PanelTabStatus state={state} dot id={AGENT_STATUS_ID} />
            </span>
            <span className="truncate">{tab.title}</span>
          </TabsTrigger>
        }
      >
        <span className="grid gap-0.5">
          {tab.title}
          <PanelTabStatus state={state} />
        </span>
      </TooltipHint>
      <TabCloseButton
        title={tab.title}
        selected={selected}
        onClose={(trigger) => {
          close(tab.id, trigger);
        }}
      />
      <DropdownMenu handle={menu.handle}>
        <DropdownMenuTrigger data-tab-menu hidden />
        <DropdownMenuContent anchor={menu.anchor}>
          <DropdownMenuItem
            onClick={(event) => {
              close(tab.id, event.currentTarget);
            }}
          >
            {t(($) => {
              return $.appShell.closeMainTab;
            })}
          </DropdownMenuItem>
          <DropdownMenuItem
            onClick={() => {
              detach(closeOthers(tab, signal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.appShell.closeOtherTabs;
            })}
          </DropdownMenuItem>
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
}

function usePanelTabs() {
  const result = useLastLoadable(panelTabs$);
  const selection = result.state === "hasData" ? result.data : undefined;
  const tabs = selection?.tabs ?? [];
  const activeId = selection?.active?.id;
  const fullscreen = useGet(panelFullscreen$);
  return {
    tabs,
    activeId,
    fullscreen,
    // Full screen shows one item, with the other tabs in its menu.
    row: Boolean(activeId) && tabs.length > 1 && !fullscreen,
  };
}

function TabRow() {
  const { t } = useTranslation();
  const activate = useSet(activatePanelTab$);
  const { tabs, activeId, row } = usePanelTabs();
  const name = usePanelTabName();
  const controls = useGet(chatPanelToggle$) === "hide";
  if (!row || !activeId) {
    return null;
  }
  return (
    <PanelHeader
      render={<div />}
      data-panel-tab-row=""
      className={cn(
        "group/panel-tabs gap-1 px-2 py-0",
        // Leave room for PanelWindowControls.
        controls &&
          "pr-20 group-not-has-[[data-slot=panel-fullscreen]]/panel-frame:pr-11",
      )}
    >
      <Tabs
        value={activeId}
        onValueChange={(id) => {
          const next = tabs.find((tab) => {
            return tab.id === id;
          });
          if (next && next.id !== activeId) {
            activate(next);
          }
        }}
        className="min-w-0"
      >
        <ScrollArea.Root className="overflow-clip mac-control:[app-region:no-drag]">
          <ScrollArea.Viewport
            focusable={false}
            className="scroll-px-6 data-has-overflow-x:overscroll-x-contain data-overflow-x-start:mask-l-from-[calc(100%-1.25rem)] data-overflow-x-end:mask-r-from-[calc(100%-1.25rem)]"
          >
            <ScrollArea.Content>
              <TabsList
                variant="plain"
                aria-label={t(($) => {
                  return $.appShell.panelTabs;
                })}
                className="h-11 w-max justify-start"
              >
                {tabs.map((tab) => {
                  return (
                    <Tab
                      key={tab.id}
                      tab={name(tab)}
                      selected={tab.id === activeId}
                    />
                  );
                })}
              </TabsList>
            </ScrollArea.Content>
          </ScrollArea.Viewport>
        </ScrollArea.Root>
      </Tabs>
      <span className="hidden shrink-0 group-has-[[data-has-overflow-x]]/panel-tabs:inline-flex">
        <PanelTabs />
      </span>
    </PanelHeader>
  );
}

/** Tabs for the whole panel. Each tool's own header becomes the row below. */
export function PanelTabRow() {
  const session = useGet(authenticatedSessionKey$);
  return <TabRow key={session} />;
}

function WindowControls() {
  const mount = useSet(mountPanelControls$);
  const { tabs, activeId, fullscreen, row } = usePanelTabs();
  const others = tabs.some((tab) => {
    return tab.id !== activeId;
  });
  return (
    <div
      data-panel-controls=""
      className={cn(
        "absolute top-0 right-2 z-30 flex h-(--panel-header-height) items-center gap-1 border-b border-transparent mac-control:[app-region:no-drag]",
        // Cover FullscreenPanel (z-40), its sibling in the panel frame.
        fullscreen &&
          "fixed top-(--sat) right-[calc(var(--sar)+0.5rem)] z-41 mac-window:top-0",
      )}
    >
      {!row && others && (
        <span data-panel-tab-menu="" className="inline-flex">
          <PanelTabs />
        </span>
      )}
      <span ref={mount} className="contents" />
      <WorkspacePanelToggle pressed />
    </div>
  );
}

/** Stay in place while the tools below them change or fill the window. */
export function PanelWindowControls() {
  const session = useGet(authenticatedSessionKey$);
  const action = useGet(chatPanelToggle$);
  return action === "hide" ? <WindowControls key={session} /> : null;
}
