import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { chatPanelToggle$ } from "../../signals/chat-page/workspace-panel-shortcut.ts";
import { graphemeSegmenter$ } from "../../signals/locale-formatters.ts";
import { revealViewTab$ } from "../../signals/view-router.ts";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Input,
  Popover,
  PopoverContent,
  PopoverItem,
  PopoverTrigger,
  PopoverTitle,
  PopoverClose,
  TooltipHint,
  PanelAction,
  ScrollArea,
  ScrollBar,
  Tabs,
  TabsList,
  TabsTrigger,
  cn,
} from "@okouai/ui";
import {
  Check,
  Bot,
  Ellipsis,
  FileText,
  Folder,
  Globe,
  Image,
  Mail,
  MessageSquare,
  Monitor,
  PanelRight,
  Paperclip,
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
  setPanelTabSearch$,
  panelTabSearch$,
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

function useClosePanelTab() {
  const close = useSet(closePanelTab$);
  const signal = useViewSignal();
  return (tab: PanelTab, trigger: HTMLElement) => {
    detach(close(tab, trigger, signal), Reason.DomCallback);
  };
}

function TabMenuTrigger({
  label,
  count,
}: {
  readonly label: string;
  readonly count: number;
}) {
  // The folded picker sits beside the chat's own ellipsis.
  const inChatHeader = useGet(chatPanelToggle$) === "show";
  return (
    <PopoverTrigger
      render={
        <PanelAction
          aria-label={label}
          className={cn(
            "shrink-0 aria-expanded:bg-state-selected",
            inChatHeader && "ml-1 w-auto gap-1 border border-divider px-2",
          )}
        >
          {inChatHeader && (
            <span aria-hidden className="text-xs tabular-nums">
              {count}
            </span>
          )}
          <Ellipsis />
        </PanelAction>
      }
    />
  );
}

function TabMenu({
  tabs,
  recent,
}: {
  readonly tabs: readonly PanelTab[];
  readonly recent: readonly PanelTab[];
}) {
  const { t } = useTranslation();
  const activeId = useGet(activePanelTabId$);
  const activate = useSet(activatePanelTab$);
  const close = useClosePanelTab();
  const search = useGet(panelTabSearch$);
  const setSearch = useSet(setPanelTabSearch$);
  if (!tabs.length) {
    return null;
  }
  const label = t(($) => {
    return $.appShell.panelTabs;
  });
  const searchable = tabs.length > 6;
  const term = searchable ? search.trim().toLocaleLowerCase() : "";
  const entries = recent.filter((tab) => {
    return tab.title.toLocaleLowerCase().includes(term);
  });
  return (
    <Popover
      onOpenChange={() => {
        setSearch("");
      }}
    >
      <TabMenuTrigger label={label} count={tabs.length} />
      <PopoverContent align="end" className="w-72 p-1 text-sm">
        <PopoverTitle className="flex items-center gap-2 px-2 py-2">
          {label}
          <span aria-hidden className="text-muted-foreground tabular-nums">
            {tabs.length}
          </span>
        </PopoverTitle>
        {searchable && (
          <Input
            type="search"
            aria-label={label}
            placeholder={label}
            value={search}
            onChange={(event) => {
              setSearch(event.target.value);
            }}
          />
        )}
        <ScrollArea.Root>
          <ScrollArea.Viewport
            focusable={false}
            className="max-h-[50vh] overscroll-contain"
          >
            <ScrollArea.Content style={{ minWidth: 0 }}>
              {entries.length === 0 && (
                <p className="p-3 text-muted-foreground">
                  {t(($) => {
                    return $.sidebar.noResults;
                  })}
                </p>
              )}
              {entries.map((tab) => {
                const Icon = icons[tab.icon];
                const selected = tab.id === activeId;
                return (
                  <div
                    key={tab.id}
                    className={cn(
                      "flex items-center rounded-lg",
                      selected && "bg-state-selected text-selected-foreground",
                    )}
                  >
                    <PopoverClose
                      render={
                        <PopoverItem
                          className="min-w-0 flex-1 text-inherit"
                          aria-current={selected}
                          onClick={() => {
                            activate(tab);
                          }}
                        />
                      }
                    >
                      <Icon aria-hidden />
                      <span className="truncate">{tab.title}</span>
                      {selected && <Check aria-hidden className="ml-auto" />}
                    </PopoverClose>
                    <PanelAction
                      className="shrink-0 text-muted-foreground hover:text-foreground"
                      aria-label={t(
                        ($) => {
                          return $.artifacts.actions.closeNamed;
                        },
                        { title: tab.title },
                      )}
                      onClick={(event) => {
                        close(tab, event.currentTarget);
                      }}
                    >
                      <X />
                    </PanelAction>
                  </div>
                );
              })}
            </ScrollArea.Content>
          </ScrollArea.Viewport>
          <ScrollBar />
        </ScrollArea.Root>
      </PopoverContent>
    </Popover>
  );
}

function ShortTitle({ title }: { readonly title: string }) {
  // Let the browser fit the prefix while keeping device numbers legible.
  const graphemes = useGet(graphemeSegmenter$);
  const parts = Array.from(graphemes.segment(title));
  const suffix = parts.at(-2)?.index ?? 0;
  return (
    <span className="flex max-w-full whitespace-nowrap">
      <span className="truncate">{title.slice(0, suffix)}</span>
      <span className="shrink-0">{title.slice(suffix)}</span>
    </span>
  );
}

function TabStrip({ tabs }: { readonly tabs: readonly PanelTab[] }) {
  const { t } = useTranslation();
  const activeId = useGet(activePanelTabId$);
  const activate = useSet(activatePanelTab$);
  const close = useClosePanelTab();
  const reveal = useSet(revealViewTab$);
  if (!activeId || tabs.length < 2) {
    return null;
  }
  return (
    <Tabs
      orientation="vertical"
      data-panel-rail=""
      value={activeId}
      onValueChange={(id) => {
        const next = tabs.find((tab) => {
          return tab.id === id;
        });
        if (next && next.id !== activeId) {
          activate(next);
        }
      }}
      className="flex w-12 shrink-0 flex-col border-l border-divider bg-background pt-(--panel-header-height) mac-control:[app-region:no-drag]"
    >
      <ScrollArea.Root className="min-h-0 flex-1 overflow-clip">
        <ScrollArea.Viewport
          focusable={false}
          className="h-full overscroll-y-contain"
        >
          <ScrollArea.Content style={{ minWidth: 0 }}>
            <TabsList
              variant="plain"
              aria-label={t(($) => {
                return $.appShell.panelTabs;
              })}
              className="flex h-auto w-full flex-col justify-start gap-1 px-0.5 py-1"
            >
              {tabs.map((tab) => {
                const Icon = icons[tab.icon];
                return (
                  <div
                    key={tab.id}
                    ref={tab.id === activeId ? reveal : undefined}
                    className="group/tab relative w-full"
                  >
                    <TooltipHint
                      side="left"
                      render={
                        <TabsTrigger
                          value={tab.id}
                          data-tab-id={tab.id}
                          aria-label={tab.title}
                          className="h-13 w-full flex-col gap-1 overflow-hidden px-0 text-[10px] leading-3 focus-visible:ring-inset data-active:text-selected-foreground"
                          onKeyDown={(event) => {
                            if (event.key === "Delete") {
                              event.preventDefault();
                              close(tab, event.currentTarget);
                            }
                          }}
                        >
                          <Icon aria-hidden />
                          <ShortTitle title={tab.title} />
                        </TabsTrigger>
                      }
                    >
                      {tab.title}
                    </TooltipHint>
                    <PanelAction
                      className="absolute -right-0.5 -top-0.5 size-5 bg-background text-muted-foreground pointer-events-none opacity-0 group-hover/tab:pointer-events-auto group-focus-within/tab:pointer-events-auto group-focus-within/tab:opacity-100 group-hover/tab:opacity-100 hover:text-foreground pointer-coarse:hidden"
                      aria-label={t(
                        ($) => {
                          return $.artifacts.actions.closeNamed;
                        },
                        { title: tab.title },
                      )}
                      onClick={(event) => {
                        close(tab, event.currentTarget);
                      }}
                    >
                      <X />
                    </PanelAction>
                  </div>
                );
              })}
            </TabsList>
          </ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar />
      </ScrollArea.Root>
    </Tabs>
  );
}

function PanelTabList({ menu }: { readonly menu: boolean }) {
  const result = useLastLoadable(panelTabs$);
  if (result.state !== "hasData") {
    return null;
  }
  return menu ? (
    <TabMenu tabs={result.data.tabs} recent={result.data.recent} />
  ) : (
    <TabStrip tabs={result.data.tabs} />
  );
}

export function PanelTabs({ menu = false }: { readonly menu?: boolean }) {
  const session = useGet(authenticatedSessionKey$);
  return <PanelTabList key={session} menu={menu} />;
}
