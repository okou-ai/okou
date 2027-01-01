import { ProjectCreateButton } from "../projects/project-row.tsx";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { MessageSquare, Search, SquarePen } from "lucide-react";
import { Button } from "@okouai/ui";
import { Skeleton } from "@okouai/ui/components/ui/skeleton";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";

import { mainStylesheetLoaded$ } from "../../signals/app-skeleton.ts";
import {
  chatThreadFilter$,
  type ChatThreadFilter,
} from "../../signals/okou-page/chat-thread-filter.ts";
import type {
  SidebarChatThreadListSignals,
  SidebarChatThreadScrollSignals,
} from "../../signals/chat-page/sidebar-chat-thread-scroll.ts";
import { selectChatThreadFilter$ } from "../../signals/okou-page/chat-thread-filter-selection.ts";
import {
  PWA_CHAT_THREAD_ROW_HEIGHT,
  pwaChatThreadScrollSignals$,
} from "../../signals/okou-page/pwa-chat-list.ts";
import { navigateToNewChat$ } from "../../signals/okou-page/nav.ts";
import { openThreeColumnSearchDialog$ } from "../../signals/okou-page/sidebar-state.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { InstatusStatusNotice } from "../components/instatus-status-notice.tsx";
import { useChatListFilterOptions } from "./sidebar-shared.tsx";
import { PwaChatTitle } from "./pwa-chat-title.tsx";
import { ForYouChatListRow } from "./sidebar-okou-row.tsx";
import { OverlayScrollArea } from "./sidebar-scroll.tsx";
import { ChatThreadListRows, ChatThreadsListMenu } from "./sidebar-threads.tsx";

function useSelectFilter() {
  const selectFilter = useSet(selectChatThreadFilter$);
  const signal = useGet(pageSignal$);
  return (filter: ChatThreadFilter) => {
    detach(selectFilter(filter, signal), Reason.DomCallback);
  };
}

function useOpenNewChat() {
  const openNewChat = useSet(navigateToNewChat$);
  const pageSignal = useGet(pageSignal$);
  return {
    open: () => {
      detach(openNewChat(pageSignal), Reason.DomCallback);
    },
  };
}

function PwaChatListHeader() {
  const shortcuts = useGet(shortcuts$);
  const { t } = useTranslation();
  const newChat = useOpenNewChat();
  const openSearch = useSet(openThreeColumnSearchDialog$);

  return (
    <header className="shrink-0 px-3 pt-2">
      <div className="flex min-w-0 items-center gap-1">
        <div className="min-w-0 flex-1">
          <PwaChatTitle />
        </div>
        <Button
          type="button"
          variant="quiet"
          size="icon"
          iconSize="lg"
          className="min-h-11 min-w-11 shrink-0"
          aria-label={t(($) => {
            return $.appShell.sidebar.searchWorkspace;
          })}
          onClick={openSearch}
        >
          <Search aria-hidden="true" />
        </Button>
        <ProjectCreateButton touch />
        <Button
          variant="quiet"
          size="icon"
          iconSize="lg"
          className="min-h-11 min-w-11 shrink-0"
          aria-label={t(($) => {
            return $.chat.newChat;
          })}
          aria-keyshortcuts={shortcuts.newChat.ariaKeyShortcuts}
          onClick={newChat.open}
        >
          <SquarePen aria-hidden="true" />
        </Button>
        <ChatThreadsListMenu touch />
      </div>
    </header>
  );
}

function ShowAllChatsButton() {
  const { showAll } = useChatListFilterOptions();
  const selectFilter = useSelectFilter();
  return (
    <Button
      variant="quiet"
      className="min-h-11"
      onClick={() => {
        selectFilter(showAll.filter);
      }}
    >
      {showAll.label}
    </Button>
  );
}

// A first visit lands on an empty list, so the start page is one tap away
// rather than behind the header icon.
function StartChatButton() {
  const { t } = useTranslation();
  const newChat = useOpenNewChat();
  return (
    <Button variant="neutral" className="min-h-11 gap-2" onClick={newChat.open}>
      <SquarePen aria-hidden="true" />
      {t(($) => {
        return $.chat.newChat;
      })}
    </Button>
  );
}

function PwaChatListEmpty({
  hasHiddenArchivedThreads,
}: {
  hasHiddenArchivedThreads: boolean;
}) {
  const { t } = useTranslation();
  const filter = useGet(chatThreadFilter$);
  const { emptyUnarchivedLabel, showAll } = useChatListFilterOptions();
  const filtered = filter === "unread" || filter === "muted";
  const selectFilter = useSelectFilter();
  const message =
    filter === "unread"
      ? t(($) => {
          return $.chat.sidebar.noUnread;
        })
      : filter === "muted"
        ? t(($) => {
            return $.chat.sidebar.noMuted;
          })
        : hasHiddenArchivedThreads
          ? emptyUnarchivedLabel
          : t(($) => {
              return $.chat.sidebar.empty;
            });

  return (
    <div className="flex flex-1 flex-col items-center justify-center gap-3 px-8 py-12 text-center text-muted-foreground">
      <MessageSquare size={28} aria-hidden="true" />
      <p className="text-sm">{message}</p>
      {filtered ? <ShowAllChatsButton /> : null}
      {!filtered && !hasHiddenArchivedThreads ? <StartChatButton /> : null}
      {hasHiddenArchivedThreads ? (
        <Button
          variant="quiet"
          className="min-h-11"
          onClick={() => {
            selectFilter(showAll.filter);
          }}
        >
          {showAll.label}
        </Button>
      ) : null}
    </div>
  );
}

function PwaChatThreads({
  count,
  listSignals,
  scrollSignals,
}: {
  count: number;
  listSignals: SidebarChatThreadListSignals;
  scrollSignals: SidebarChatThreadScrollSignals;
}) {
  const { t } = useTranslation();
  const hasHiddenArchivedThreads =
    useLastResolved(listSignals.hasHiddenArchivedThreads$) ?? false;

  if (count === 0) {
    return (
      <PwaChatListEmpty hasHiddenArchivedThreads={hasHiddenArchivedThreads} />
    );
  }

  return (
    <OverlayScrollArea
      scrollSignals={scrollSignals}
      contentClassName="px-3 pb-3"
      aria-label={t(($) => {
        return $.chat.sidebar.chatThreads;
      })}
    >
      <ChatThreadListRows
        listSignals={listSignals}
        rowHeight={PWA_CHAT_THREAD_ROW_HEIGHT}
        touch
        layout="list"
        shortcuts={false}
      >
        {(showAllChatsRow) => {
          return showAllChatsRow ? (
            <div className="flex h-15 w-full items-center pb-1">
              <ShowAllChatsButton />
            </div>
          ) : null;
        }}
      </ChatThreadListRows>
    </OverlayScrollArea>
  );
}

function PwaChatListBody() {
  const { t } = useTranslation();
  const scrollSignals = useGet(pwaChatThreadScrollSignals$);
  const listSignals = useGet(scrollSignals.list$);
  const count = useLastLoadable(listSignals.count$);
  // The viewport measures its height when it mounts. Before the main
  // stylesheet bounds it, that height is the whole list's.
  const stylesheetLoaded = useLastResolved(mainStylesheetLoaded$) === true;

  if (count.state === "loading" || !stylesheetLoaded) {
    return (
      <div className="space-y-3 px-4 py-3" aria-busy="true">
        {[0, 1, 2, 3, 4, 5].map((index) => {
          return <Skeleton key={index} className="h-11 w-full" />;
        })}
      </div>
    );
  }
  if (count.state === "hasError") {
    return (
      <p role="alert" className="px-4 py-8 text-sm text-muted-foreground">
        {t(($) => {
          return $.appShell.pwaNavigation.chatListUnavailable;
        })}
      </p>
    );
  }
  return (
    <PwaChatThreads
      count={count.data}
      listSignals={listSignals}
      scrollSignals={scrollSignals}
    />
  );
}

function PwaChatListContent() {
  const filter = useGet(chatThreadFilter$);
  return <PwaChatListBody key={filter} />;
}

export function PwaChatListPage() {
  return (
    <div className="flex h-full min-h-0 flex-col">
      <PwaChatListHeader />
      <div className="px-3">
        <ForYouChatListRow touch />
      </div>
      <InstatusStatusNotice placement="list" />
      <PwaChatListContent />
    </div>
  );
}
