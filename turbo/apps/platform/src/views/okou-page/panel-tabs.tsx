import { revealViewTab$ } from "../../signals/view-router.ts";
import { useGet, useLoadable, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  PanelAction,
  ScrollArea,
  ScrollBar,
  Tabs,
  TabsList,
  TabsTrigger,
  cn,
} from "@okouai/ui";
import {
  AppWindow,
  Bot,
  ChevronDown,
  FileText,
  Folder,
  Globe,
  Image,
  Mail,
  MessageSquare,
  Monitor,
  PanelRight,
  Paperclip,
  Pin,
  Terminal,
  Route,
  X,
  Zap,
} from "lucide-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  activatePanelTab$,
  activePanelTabId$,
  closePanelTab$,
  hiddenPanelCount$,
  panelTabs$,
} from "../../signals/chat-page/panel-tabs.ts";
import type { PanelTab } from "../../signals/external/panel-tab-store.ts";

const icons = {
  start: PanelRight,
  skill: Route,
  chat: MessageSquare,
  sharedThread: MessageSquare,
  artifact: FileText,
  artifacts: Folder,
  attachment: Paperclip,
  image: Image,
  device: Monitor,
  dashboard: Monitor,
  desktop: Monitor,
  computers: Monitor,
  queue: Monitor,
  terminal: Terminal,
  agent: Bot,
  project: Folder,
  mail: Mail,
  mails: Mail,
  "mail-batch": Mail,
  browser: Globe,
  automations: Zap,
} as const;

function TabName({ tab }: { readonly tab: PanelTab }) {
  const Icon = icons[tab.icon];
  return (
    <>
      <Icon aria-hidden />
      <span className="truncate">{tab.title}</span>
    </>
  );
}

function TabMenu({ tabs }: { readonly tabs: readonly PanelTab[] }) {
  const { t } = useTranslation();
  const count = useLoadable(hiddenPanelCount$);
  const activate = useSet(activatePanelTab$);
  if (!tabs.length) {
    return null;
  }
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            size="sm"
            variant="quiet"
            className="gap-1 px-2 text-muted-foreground"
            aria-label={t(($) => {
              return $.appShell.panelTabs;
            })}
          />
        }
      >
        <AppWindow aria-hidden />
        {count.state === "hasData" ? count.data : tabs.length}
        <ChevronDown aria-hidden />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="max-w-72">
        {tabs.map((tab) => {
          return (
            <DropdownMenuItem
              key={tab.id}
              onClick={() => {
                activate(tab);
              }}
            >
              <TabName tab={tab} />
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function TabStrip({ tabs }: { readonly tabs: readonly PanelTab[] }) {
  const { t } = useTranslation();
  const activeId = useGet(activePanelTabId$);
  const activate = useSet(activatePanelTab$);
  const close = useSet(closePanelTab$);
  const reveal = useSet(revealViewTab$);
  if (!activeId || tabs.length < 2) {
    return null;
  }
  return (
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
      className="shrink-0 border-b border-border bg-background px-2"
    >
      {/* The Mac window's drag strip covers this row. Exclude the tabs. */}
      <ScrollArea.Root className="overflow-clip mac-control:[app-region:no-drag]">
        <ScrollArea.Viewport
          focusable={false}
          className="data-has-overflow-x:overscroll-x-contain"
        >
          <ScrollArea.Content>
            <TabsList
              variant="plain"
              aria-label={t(($) => {
                return $.appShell.panelTabs;
              })}
              className="h-11 w-max justify-start"
            >
              {tabs.map((tab, index) => {
                const neighbor = tabs[index + 1] ?? tabs[index - 1];
                const pinned =
                  new URLSearchParams(tab.query).get("pnl_pinned") === "1";
                const selected = tab.id === activeId;
                return (
                  <div
                    key={tab.id}
                    ref={selected ? reveal : undefined}
                    className="group/tab relative h-full min-w-24 max-w-48 shrink py-1.5"
                  >
                    <TabsTrigger
                      value={tab.id}
                      data-tab-id={tab.id}
                      className="w-full justify-start px-2 pr-8 text-[13px] before:absolute before:inset-0 focus-visible:ring-inset"
                      onKeyDown={(event) => {
                        if (event.key === "Delete") {
                          event.preventDefault();
                          close(tab.id, neighbor, event.currentTarget);
                        }
                      }}
                    >
                      <TabName tab={tab} />
                    </TabsTrigger>
                    <span className="absolute top-1/2 right-1 flex -translate-y-1/2 items-center">
                      {pinned && (
                        <Pin
                          aria-hidden
                          className="pointer-events-none absolute size-3.5 justify-self-center fill-current text-muted-foreground group-focus-within/tab:hidden group-hover/tab:hidden pointer-coarse:hidden left-1"
                        />
                      )}
                      <PanelAction
                        className={cn(
                          "size-6 text-muted-foreground hover:text-foreground",
                          (pinned || !selected) &&
                            "pointer-fine:opacity-0 pointer-fine:group-hover/tab:opacity-100 pointer-fine:group-focus-within/tab:opacity-100",
                        )}
                        aria-label={t(
                          ($) => {
                            return $.artifacts.actions.closeNamed;
                          },
                          { title: tab.title },
                        )}
                        onClick={(event) => {
                          close(tab.id, neighbor, event.currentTarget);
                        }}
                      >
                        <X />
                      </PanelAction>
                    </span>
                  </div>
                );
              })}
            </TabsList>
          </ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar orientation="horizontal" />
      </ScrollArea.Root>
    </Tabs>
  );
}

function PanelTabList() {
  const result = useLastLoadable(panelTabs$);
  return result.state === "hasData" ? (
    <TabStrip tabs={result.data.tabs} />
  ) : null;
}

function PanelTabMenu() {
  const result = useLoadable(panelTabs$);
  return result.state === "hasData" ? (
    <TabMenu tabs={result.data.tabs} />
  ) : null;
}

export function PanelTabs({ menu = false }: { readonly menu?: boolean }) {
  const session = useGet(authenticatedSessionKey$);
  return menu ? <PanelTabMenu key={session} /> : <PanelTabList key={session} />;
}
