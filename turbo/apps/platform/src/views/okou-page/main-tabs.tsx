import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { openRenameChatThreadDialogForThreadId$ } from "../../signals/chat-page/chat-thread-rename.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatTitle, ChatThreadEmojiMenuButton } from "./chat-title.tsx";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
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
  chatThreadMetaMap$,
  optimisticChatThreadCreateIds$,
} from "../../signals/chat-page/chat-thread-event-sourcing.ts";
import { getChatThreadTitleParts } from "../../signals/chat-page/chat-thread-title.ts";
import {
  activateMainTab$,
  closeMainTab$,
  mainTabs$,
  moveMainTab$,
  openMainTab$,
  type MainTab,
  type MainTabSelection,
} from "../../signals/chat-page/main-tabs.ts";
import { MainTabStrip } from "./main-tab-strip.tsx";

interface NamedTab extends MainTab {
  readonly title: string;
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
      {emoji ? (
        <span aria-hidden className="font-family-emoji shrink-0">
          {emoji}
        </span>
      ) : (
        <Icon aria-hidden />
      )}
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

function MultipleTabs({ selection }: { selection: MainTabSelection }) {
  const { t } = useTranslation();
  const projects = useGet(projects$);
  const threads = useGet(chatThreadMetaMap$);
  const creating = useGet(optimisticChatThreadCreateIds$);
  const openRename = useSet(openRenameChatThreadDialogForThreadId$);
  const viewSignal = useViewSignal();
  const activate = useSet(activateMainTab$);
  const close = useSet(closeMainTab$);
  const move = useSet(moveMainTab$);
  const tabs = selection.tabs.map((tab) => {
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
          threads.get(page.threadId)?.title ||
          t(($) => {
            return $.chat.newChat;
          });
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
  const current = tabs.find((tab) => {
    return tab.id === selection.active.id;
  });
  const active = selection.active.page;
  const editable =
    active.type === "chat" &&
    threads.has(active.threadId) &&
    !creating.has(active.threadId);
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
          editable
            ? () => {
                detach(
                  openRename(active.threadId, viewSignal),
                  Reason.DomCallback,
                );
              }
            : undefined
        }
        iconAction={
          editable &&
          current && (
            <ChatThreadEmojiMenuButton
              overlay
              threadId={active.threadId}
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

function SingleChatTitle({ threadId }: { readonly threadId: string }) {
  const { t } = useTranslation();
  const chat = useGet(chatThreadMetaMap$).get(threadId);
  const creating = useGet(optimisticChatThreadCreateIds$);
  return chat ? (
    <ChatTitle
      threadId={threadId}
      title={chat.title}
      editable={!creating.has(threadId)}
      emptyTitle={t(($) => {
        return $.chat.newChat;
      })}
    />
  ) : null;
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
