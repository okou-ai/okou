import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  PanelAction,
  PanelHeader,
  ScrollArea,
  Skeleton,
  Tabs,
  TabsList,
  TabsTrigger,
  TooltipHint,
  cn,
  useDropdownMenuAtPointer,
} from "@okouai/ui";
import {
  GitBranch,
  Globe,
  Laptop,
  Package,
  Plus,
  Smartphone,
} from "lucide-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { currentChatThreadId$ } from "../../signals/chat-thread-list.ts";
import {
  openProjectGit$,
  openThreadArtifacts$,
  openThreadBrowserSession$,
} from "../../signals/chat-page/panel-coordinator.ts";
import {
  activatePanelTab$,
  activePanelTabId$,
  agentStates$,
  closeOtherPanelTabs$,
  panelFullscreen$,
  panelTabs$,
  panelTabState,
} from "../../signals/chat-page/panel-tabs.ts";
import { mountPanelControls$ } from "../../signals/chat-page/panel-controls.ts";
import { chatPanelToggle$ } from "../../signals/chat-page/workspace-panel-shortcut.ts";
import type { PanelTab } from "../../signals/external/panel-tab-store.ts";
import { currentLocalProjectId$ } from "../../signals/projects/project-git-workspace.ts";
import { computerCatalog$ } from "../../signals/remote-device-directory.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { revealViewTab$ } from "../../signals/view-router.ts";
import { ComputerPresenceBadge } from "./computer-identity.tsx";
import { TabCloseButton } from "./main-tab-strip.tsx";
import {
  panelTabIcons,
  PanelTabs,
  PanelTabStatus,
  useClosePanelTab,
} from "./panel-tabs.tsx";
import {
  RemoteDeviceLoadError,
  useDeviceHost,
} from "./remote-device-directory.tsx";
import { useOpenDevice } from "./workspace-directory.tsx";
import { WorkspacePanelToggle } from "./workspace-panel-toggle.tsx";

function NewDeviceItem({ device }: { readonly device: RemoteDirectoryDevice }) {
  const { t } = useTranslation();
  const connection = device.connections[0];
  const host = useDeviceHost(connection);
  const open = useOpenDevice();
  const offline = host?.status === "offline";
  const Icon = connection?.kind === "android" ? Smartphone : Laptop;
  return (
    <DropdownMenuItem
      disabled={offline}
      onClick={() => {
        open({
          type: "node",
          deviceId: device.id,
          connectionId:
            device.connections.length === 1 ? connection?.id : undefined,
        });
      }}
    >
      <span className="grid size-4 shrink-0">
        <Icon aria-hidden className="col-start-1 row-start-1" />
        {host && <ComputerPresenceBadge online={!offline} />}
      </span>
      <span className="min-w-0 flex-1 truncate" dir="auto">
        {device.displayName}
      </span>
      {offline && (
        <span aria-hidden className="text-xs text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.offline;
          })}
        </span>
      )}
    </DropdownMenuItem>
  );
}

function ThreadItems({ threadId }: { readonly threadId: string }) {
  const { t } = useTranslation();
  const openBrowser = useSet(openThreadBrowserSession$);
  const openArtifacts = useSet(openThreadArtifacts$);
  return (
    <>
      <DropdownMenuItem
        onClick={() => {
          openBrowser(threadId);
        }}
      >
        <Globe />
        {t(($) => {
          return $.browserSession.title;
        })}
      </DropdownMenuItem>
      <DropdownMenuItem
        onClick={() => {
          openArtifacts(threadId);
        }}
      >
        <Package />
        {t(($) => {
          return $.artifacts.sidebar.panelTitle;
        })}
      </DropdownMenuItem>
    </>
  );
}

// Mounted with the open menu, so an idle panel never loads the device list.
function DeviceItems() {
  const { t } = useTranslation();
  const catalog = useLastLoadable(computerCatalog$);
  if (catalog.state === "loading") {
    return <Skeleton className="h-9" />;
  }
  if (catalog.state === "hasError") {
    return <RemoteDeviceLoadError />;
  }
  const devices = catalog.data.filter((device) => {
    return device.connections.length > 0;
  });
  if (!devices.length) {
    return (
      <p className="px-2 py-1.5 text-sm text-muted-foreground">
        {t(($) => {
          return $.remoteDevices.empty;
        })}
      </p>
    );
  }
  return devices.map((device) => {
    return <NewDeviceItem key={device.id} device={device} />;
  });
}

function NewPanelTab() {
  const { t } = useTranslation();
  const threadId = useGet(currentChatThreadId$);
  const projectId = useGet(currentLocalProjectId$);
  const openGit = useSet(openProjectGit$);
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <PanelAction
            className="shrink-0 text-muted-foreground hover:text-foreground aria-expanded:bg-state-selected"
            aria-label={t(($) => {
              return $.appShell.panelStart.title;
            })}
          >
            <Plus />
          </PanelAction>
        }
      />
      <DropdownMenuContent align="end" className="w-60">
        <DeviceItems />
        {(threadId || projectId) && <DropdownMenuSeparator />}
        {threadId && <ThreadItems threadId={threadId} />}
        {projectId && (
          <DropdownMenuItem
            onClick={() => {
              openGit(projectId);
            }}
          >
            <GitBranch />
            {t(($) => {
              return $.appShell.panelStart.gitChanges;
            })}
          </DropdownMenuItem>
        )}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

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
      className={cn(
        "group/tab relative flex h-full min-w-31 max-w-50 shrink items-center py-1.5",
        selected && "min-w-37",
      )}
      onAuxClick={(event) => {
        if (event.button === 1) {
          close(tab, event.currentTarget);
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
            className={cn(
              "w-full min-w-0 justify-start px-2 text-[13px] focus-visible:ring-inset",
              selected && "pr-8",
            )}
            onKeyDown={(event) => {
              if (event.key === "Delete") {
                event.preventDefault();
                close(tab, event.currentTarget);
              }
            }}
          >
            <span className="relative shrink-0">
              <Icon aria-hidden />
              <PanelTabStatus state={state} dot id={AGENT_STATUS_ID} />
            </span>
            {/* The close button appears over the end of an inactive name. */}
            <span
              className={cn(
                "truncate",
                !selected &&
                  "pr-6 pointer-fine:pr-0 pointer-fine:group-hover/tab:mask-r-from-[calc(100%-2.25rem)] pointer-fine:group-hover/tab:mask-r-to-[calc(100%-1.25rem)] pointer-fine:group-focus-within/tab:mask-r-from-[calc(100%-2.25rem)] pointer-fine:group-focus-within/tab:mask-r-to-[calc(100%-1.25rem)]",
              )}
            >
              {tab.title}
            </span>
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
          close(tab, trigger);
        }}
      />
      <DropdownMenu handle={menu.handle}>
        <DropdownMenuTrigger data-tab-menu hidden />
        <DropdownMenuContent anchor={menu.anchor}>
          <DropdownMenuItem
            onClick={(event) => {
              close(tab, event.currentTarget);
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
  const activeId = useGet(activePanelTabId$);
  const fullscreen = useGet(panelFullscreen$);
  const tabs = result.state === "hasData" ? result.data.tabs : [];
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
            <ScrollArea.Content style={{ minWidth: 0 }}>
              <TabsList
                variant="plain"
                aria-label={t(($) => {
                  return $.appShell.panelTabs;
                })}
                className="flex h-11 w-full justify-start"
              >
                {tabs.map((tab) => {
                  return (
                    <Tab
                      key={tab.id}
                      tab={tab}
                      selected={tab.id === activeId}
                    />
                  );
                })}
              </TabsList>
            </ScrollArea.Content>
          </ScrollArea.Viewport>
        </ScrollArea.Root>
      </Tabs>
      <NewPanelTab />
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
        fullscreen && "fixed top-(--sat) right-[calc(var(--sar)+0.5rem)] z-41",
      )}
    >
      {!row && !fullscreen && <NewPanelTab />}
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
