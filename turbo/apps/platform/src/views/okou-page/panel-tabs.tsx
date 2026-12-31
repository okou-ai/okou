import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { chatPanelToggle$ } from "../../signals/chat-page/workspace-panel-shortcut.ts";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Input,
  Popover,
  PopoverContent,
  PopoverItem,
  PopoverTrigger,
  PopoverTitle,
  PopoverClose,
  PanelAction,
  ScrollArea,
  ScrollBar,
  cn,
} from "@okouai/ui";
import {
  Check,
  ChevronDown,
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
  Route,
  X,
  Zap,
} from "lucide-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  activatePanelTab$,
  panelDirectoryTitle$,
  panelDetailTitle$,
  savedPanelTitles$,
  closePanelTab$,
  panelTabState,
  type PanelTabState,
  setPanelTabSearch$,
  panelTabSearch$,
  panelTabs$,
  agentStates$,
} from "../../signals/chat-page/panel-tabs.ts";
import { AgentStatus } from "./agent-status.tsx";
import type { PanelTab } from "../../signals/external/panel-tab-store.ts";

export const panelTabIcons = {
  start: PanelRight,
  skill: Route,
  chat: MessageSquare,
  sharedThread: MessageSquare,
  artifact: FileText,
  artifacts: Folder,
  attachment: Paperclip,
  image: Image,
  node: Monitor,
  computers: Monitor,
  queue: Monitor,
  mail: Mail,
  mails: Mail,
  "mail-batch": Mail,
  browser: Globe,
  automations: Zap,
} as const;

export function useClosePanelTab() {
  const close = useSet(closePanelTab$);
  const signal = useViewSignal();
  return (tab: PanelTab, trigger: HTMLElement) => {
    detach(close(tab, trigger, signal), Reason.DomCallback);
  };
}

/** The live agent state behind a tab. Quiet states stay in the tool itself. */
export function PanelTabStatus({
  state,
  dot = false,
  id,
}: {
  readonly state: PanelTabState | undefined;
  readonly id?: string;
  readonly dot?: boolean;
}) {
  if (!state) {
    return null;
  }
  return dot ? (
    <span
      className={cn(
        "absolute -right-0.5 -bottom-0.5 size-2 rounded-full ring-2 ring-background",
        state === "blocked" ? "bg-amber-500" : "bg-sky-500",
      )}
    >
      <span id={id} className="sr-only">
        <AgentStatus session={{ state }} />
      </span>
    </span>
  ) : (
    <AgentStatus session={{ state }} />
  );
}

function TabMenuTrigger({
  label,
  count,
  waiting,
}: {
  readonly label: string;
  readonly count: number;
  readonly waiting: boolean;
}) {
  // The folded picker sits beside the chat's own ellipsis.
  const inChatHeader = useGet(chatPanelToggle$) === "show";
  return (
    <PopoverTrigger
      render={
        <PanelAction
          aria-label={label}
          className={cn(
            "relative shrink-0 aria-expanded:bg-state-selected",
            !inChatHeader && "text-muted-foreground hover:text-foreground",
            inChatHeader && "ml-1 w-auto gap-1 border border-divider px-2",
          )}
        >
          {inChatHeader && (
            <span aria-hidden className="text-xs tabular-nums">
              {count}
            </span>
          )}
          {inChatHeader ? <Ellipsis /> : <ChevronDown />}
          {waiting && (
            <span className="absolute top-1 right-1">
              <PanelTabStatus state="blocked" dot />
            </span>
          )}
        </PanelAction>
      }
    />
  );
}

function PanelTabList() {
  const selection = useLastResolved(panelTabs$);
  const activeId = selection?.active?.id;
  const name = usePanelTabName();
  const tabs = selection?.recent ?? [];
  const { t } = useTranslation();
  const activate = useSet(activatePanelTab$);
  const states = useGet(agentStates$);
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
  const entries = tabs.map(name).filter((tab) => {
    return tab.title.toLocaleLowerCase().includes(term);
  });
  return (
    <Popover
      onOpenChange={() => {
        setSearch("");
      }}
    >
      <TabMenuTrigger
        label={label}
        count={tabs.length}
        waiting={tabs.some((tab) => {
          return (
            tab.id !== activeId && panelTabState(tab, states) === "blocked"
          );
        })}
      />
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
                const Icon = panelTabIcons[tab.icon];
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
                      <PanelTabStatus state={panelTabState(tab, states)} />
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

// Resolve labels separately from selection, just like the main tabs. The
// menu and the strip must agree even during the first preview of a file.
export function usePanelTabName() {
  const directoryTitle = useGet(panelDirectoryTitle$);
  const detail = useLastResolved(panelDetailTitle$);
  const saved = useLastResolved(savedPanelTitles$);
  return (tab: PanelTab) => {
    const title =
      directoryTitle(tab) ||
      (detail?.query === tab.query && detail.title) ||
      saved?.get(tab.query) ||
      tab.title;
    return { ...tab, title };
  };
}

/** Every open tab, most recent first. */
export function PanelTabs() {
  const session = useGet(authenticatedSessionKey$);
  return <PanelTabList key={session} />;
}
