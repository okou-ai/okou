import type { ReactNode } from "react";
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
import { desktopWorkspaceMode$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { projects$ } from "../../signals/projects/projects.ts";
import { chatThreadMetaMap$ } from "../../signals/chat-page/chat-thread-event-sourcing.ts";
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
import { WorkspaceTabs } from "./workspace-tabs.tsx";

interface NamedTab extends MainTab {
  readonly title: string;
}

function tabName(tab: NamedTab) {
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
      <span className="truncate">{text}</span>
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

function MultipleTabs({
  selection,
  children,
}: {
  selection: MainTabSelection;
  children?: ReactNode;
}) {
  const { t } = useTranslation();
  const projects = useGet(projects$);
  const threads = useGet(chatThreadMetaMap$);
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
  return (
    <>
      <WorkspaceTabs
        placement="main"
        tabs={tabs}
        activeId={selection.active.id}
        label={t(($) => {
          return $.appShell.mainTabs;
        })}
        activate={activate}
        close={(id, neighbor) => {
          close(selection, id, neighbor);
        }}
        renderName={tabName}
        move={move}
        activeTitle={selection.active.page.type === "chat" ? children : null}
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

function MainTabList({ children }: { readonly children?: ReactNode }) {
  const { t } = useTranslation();
  const result = useLastLoadable(mainTabs$);
  const close = useSet(closeMainTab$);
  const open = useSet(openMainTab$);
  const menu = useDropdownMenuAtPointer();
  const selection = result.state === "hasData" ? result.data : null;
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
        <MultipleTabs selection={selection}>{children}</MultipleTabs>
      ) : (
        <>
          {children}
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
                  close(single, single.active.id);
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

export function MainTabs({ children }: { readonly children?: ReactNode }) {
  const desktop = useGet(desktopWorkspaceMode$);
  const session = useGet(authenticatedSessionKey$);
  return desktop ? (
    <MainTabList key={session}>{children}</MainTabList>
  ) : (
    children
  );
}
