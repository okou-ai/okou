import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { openRenameChatThreadDialogForThreadId$ } from "../../signals/chat-page/chat-thread-rename.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ChatTabSpinner,
  ChatTitle,
  ChatThreadEmojiMenuButton,
} from "./chat-title.tsx";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  PanelAction,
  useDropdownMenuAtPointer,
} from "@okouai/ui";
import { ChevronDown, Folder, House, MessageSquare, Plus } from "lucide-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { projects$ } from "../../signals/projects/projects.ts";
import {
  chatThreadsById$,
  optimisticChatThreadCreateIds$,
  type ChatThreadSignals,
} from "../../signals/chat-page/chat-thread-event-sourcing.ts";
import { getChatThreadTitleParts } from "../../signals/chat-page/chat-thread-title.ts";
import {
  activateMainTab$,
  closeMainTab$,
  mainTabChatTitles$,
  mainTabs$,
  moveMainTab$,
  openMainTab$,
  type MainTab,
  type MainTabSelection,
} from "../../signals/chat-page/main-tabs.ts";
import { sidebarActiveThreadIds$ } from "../../signals/chat-page/chat-thread-indicators.ts";
import { sidebarUnreadThreadIds$ } from "../../signals/chat-page/sidebar-unread-threads.ts";
import {
  panelCollapsed$,
  sideChatId$,
} from "../../signals/chat-page/panel-location.ts";
import { UnreadIndicator } from "./unread-indicator.tsx";
import { MainTabStrip } from "./main-tab-strip.tsx";

interface NamedTab extends MainTab {
  readonly title: string;
  readonly indicator?: "running" | "unread";
  readonly description?: string;
}

function tabName(tab: NamedTab, selected = false) {
  const { type } = tab.page;
  const Icon =
    type === "project" ? Folder : type === "home" ? House : MessageSquare;
  const { emoji, text } =
    type === "chat"
      ? getChatThreadTitleParts(tab.title)
      : { emoji: null, text: tab.title };
  return (
    <>
      <span
        aria-hidden
        className="relative flex size-4 shrink-0 items-center justify-center"
      >
        {emoji ? (
          <span className="font-family-emoji leading-none">{emoji}</span>
        ) : (
          <Icon />
        )}
        {tab.indicator === "running" && <ChatTabSpinner compact />}
        {tab.indicator === "unread" && (
          <span className="pointer-events-none absolute -right-0.5 -bottom-0.5 flex rounded-full ring-1 ring-background">
            <UnreadIndicator />
          </span>
        )}
      </span>
      <span
        className="truncate"
        data-testid={
          selected && type === "chat" ? "chat-thread-header-title" : undefined
        }
      >
        {text}
      </span>
    </>
  );
}

function NewTabButton() {
  const { t } = useTranslation();
  const open = useSet(openMainTab$);
  return (
    <PanelAction
      data-new-tab
      aria-label={t(($) => {
        return $.browserViewer.newTab;
      })}
      className="shrink-0 text-muted-foreground hover:text-foreground"
      onClick={() => {
        open({ type: "home" });
      }}
    >
      <Plus />
    </PanelAction>
  );
}

function sameTitleMap(
  previous: ReadonlyMap<string, string | null>,
  next: ReadonlyMap<string, string | null>,
): boolean {
  if (previous.size !== next.size) {
    return false;
  }
  for (const [id, title] of previous) {
    if (!next.has(id) || next.get(id) !== title) {
      return false;
    }
  }
  return true;
}

function useNamedTabs(selection: MainTabSelection) {
  const { t } = useTranslation();
  const projects = useGet(projects$);
  const chatTitles = useLastResolved(mainTabChatTitles$, {
    equalityFn: sameTitleMap,
  });
  const running = useLastResolved(sidebarActiveThreadIds$);
  const unread = useLastResolved(sidebarUnreadThreadIds$);
  const sideChatId = useGet(sideChatId$);
  const collapsed = useGet(panelCollapsed$);
  const creating = useGet(optimisticChatThreadCreateIds$);
  const tabs = selection.tabs.map((tab): NamedTab => {
    const page = tab.page;
    let title: string;
    switch (page.type) {
      case "home": {
        title = t(($) => {
          return $.appShell.homeTab;
        });
        break;
      }
      case "chat": {
        title =
          chatTitles?.get(page.threadId) ||
          t(($) => {
            return $.chat.newChat;
          });
        if (running?.has(page.threadId)) {
          return {
            ...tab,
            title,
            indicator: "running",
            description: t(($) => {
              return $.activity.statuses.running;
            }),
          };
        }
        if (
          tab.id !== selection.active.id &&
          (collapsed || sideChatId !== page.threadId) &&
          unread?.has(page.threadId)
        ) {
          return {
            ...tab,
            title,
            indicator: "unread",
            description: t(($) => {
              return $.chat.sidebar.unread;
            }),
          };
        }
        break;
      }
      case "project": {
        title =
          projects.find((p) => {
            return p.id === page.projectId;
          })?.name ??
          t(($) => {
            return $.projects.project;
          });
        break;
      }
    }
    return { ...tab, title };
  });
  const active = selection.active.page;
  const editable =
    active.type === "chat" &&
    (chatTitles?.has(active.threadId) ?? false) &&
    !creating.has(active.threadId);
  return { tabs, editableChat: editable ? active : null };
}

function MultipleTabs({ selection }: { selection: MainTabSelection }) {
  const { t } = useTranslation();
  const { tabs, editableChat } = useNamedTabs(selection);
  const openRename = useSet(openRenameChatThreadDialogForThreadId$);
  const viewSignal = useViewSignal();
  const activate = useSet(activateMainTab$);
  const close = useSet(closeMainTab$);
  const move = useSet(moveMainTab$);
  const current = tabs.find((tab) => {
    return tab.id === selection.active.id;
  });
  return (
    <>
      <MainTabStrip
        tabs={tabs}
        activeId={selection.active.id}
        label={t(($) => {
          return $.appShell.mainTabs;
        })}
        activate={activate}
        close={(id) => {
          detach(close(id, viewSignal), Reason.DomCallback);
        }}
        renderName={tabName}
        move={move}
        rename={
          editableChat
            ? () => {
                detach(
                  openRename(editableChat.threadId, viewSignal),
                  Reason.DomCallback,
                );
              }
            : undefined
        }
        iconAction={
          editableChat &&
          current && (
            <ChatThreadEmojiMenuButton
              overlay
              threadId={editableChat.threadId}
              title={current.title}
              emoji={getChatThreadTitleParts(current.title).emoji}
            />
          )
        }
      />
      <NewTabButton />
      <DropdownMenu>
        <DropdownMenuTrigger
          render={
            <Button
              variant="quiet"
              size="icon-sm"
              className="invisible shrink-0 text-muted-foreground group-has-[[data-has-overflow-x]]/main-tabs:visible @max-[26rem]/chat-header:visible @max-[26rem]/chat-header:order-first @max-[26rem]/chat-header:min-w-0 @max-[26rem]/chat-header:w-auto @max-[26rem]/chat-header:shrink @max-[26rem]/chat-header:px-1"
              aria-description={current?.description}
              aria-label={t(($) => {
                return $.browserViewer.allTabs;
              })}
            />
          }
        >
          {current && (
            <span className="hidden min-w-0 items-center gap-1.5 text-foreground @max-[26rem]/chat-header:flex">
              {tabName(current)}
            </span>
          )}
          <ChevronDown aria-hidden />
        </DropdownMenuTrigger>

        <DropdownMenuContent align="end" className="max-w-72">
          {tabs.map((tab) => {
            return (
              <DropdownMenuItem
                key={tab.id}
                aria-description={tab.description}
                aria-current={
                  selection.active.id === tab.id ? "page" : undefined
                }
                onClick={() => {
                  activate(tab);
                }}
              >
                {tabName(tab)}
              </DropdownMenuItem>
            );
          })}
        </DropdownMenuContent>
      </DropdownMenu>
    </>
  );
}

function SingleChatTitleContent({
  thread,
}: {
  readonly thread: ChatThreadSignals;
}) {
  const { t } = useTranslation();
  const title = useGet(thread.title$);
  const running = useLastResolved(sidebarActiveThreadIds$);
  const creating = useGet(optimisticChatThreadCreateIds$);
  return (
    <ChatTitle
      threadId={thread.id}
      title={title}
      editable={!creating.has(thread.id)}
      running={running?.has(thread.id)}
      emptyTitle={t(($) => {
        return $.chat.newChat;
      })}
    />
  );
}

function SingleChatTitle({ threadId }: { readonly threadId: string }) {
  const thread = useGet(chatThreadsById$).get(threadId);
  return thread ? <SingleChatTitleContent thread={thread} /> : null;
}

function MainTabList() {
  const viewSignal = useViewSignal();
  const { t } = useTranslation();
  const result = useLastLoadable(mainTabs$);
  const close = useSet(closeMainTab$);
  const open = useSet(openMainTab$);
  const menu = useDropdownMenuAtPointer();
  const selection = result.state === "hasData" ? result.data : null;
  // The first read may restore several tabs. Never paint a guessed single
  // title while waiting for the workspace list.
  if (!selection && result.state !== "hasError") {
    return null;
  }
  const last = selection?.lastClosed;
  const single =
    selection?.tabs.length === 1 && selection.active.page.type !== "home"
      ? selection
      : null;
  return (
    <div
      data-main-tabs
      className="group/main-tabs flex min-w-0 items-center gap-1 mac-control:[app-region:no-drag]"
      onContextMenu={(event) => {
        const trigger =
          event.currentTarget.querySelector<HTMLElement>("[data-tab-menu]");
        if (trigger && !event.defaultPrevented) {
          event.preventDefault();
          menu.openAt(trigger, event);
        }
      }}
    >
      {selection && selection.tabs.length > 1 ? (
        <MultipleTabs selection={selection} />
      ) : (
        <>
          {single?.active.page.type === "chat" && (
            <SingleChatTitle threadId={single.active.page.threadId} />
          )}
          <NewTabButton />
        </>
      )}
      {(single || last) && (
        <DropdownMenu handle={menu.handle}>
          <DropdownMenuTrigger data-tab-menu hidden />
          <DropdownMenuContent anchor={menu.anchor}>
            {single && (
              <DropdownMenuItem
                onClick={() => {
                  detach(
                    close(single.active.id, viewSignal),
                    Reason.DomCallback,
                  );
                }}
              >
                {t(($) => {
                  return $.appShell.closeMainTab;
                })}
              </DropdownMenuItem>
            )}
            {last && (
              <DropdownMenuItem
                onClick={() => {
                  open(last);
                }}
              >
                {t(($) => {
                  return $.appShell.reopenTab;
                })}
              </DropdownMenuItem>
            )}
          </DropdownMenuContent>
        </DropdownMenu>
      )}
    </div>
  );
}

export function MainTabs() {
  const session = useGet(authenticatedSessionKey$);
  return <MainTabList key={session} />;
}
