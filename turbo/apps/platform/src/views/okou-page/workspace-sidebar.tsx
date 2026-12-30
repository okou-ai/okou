import {
  Button,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  Input,
  Kbd,
  getShortcutParts,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  Check,
  ListFilter,
  MessageCircle,
  Monitor,
  Package,
  Plug,
  Search,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { GLOBAL_KEYBOARD_SHORTCUTS } from "../../lib/global-keyboard-shortcuts.ts";
import { activeRoute$ } from "../../signals/active-route.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { showChatThreadInbox$ } from "../../signals/okou-page/chat-thread-filter-selection.ts";
import { openThreeColumnSearchDialog$ } from "../../signals/okou-page/sidebar-state.ts";
import {
  sidebarSections,
  type SidebarSection,
} from "../../signals/okou-page/workspace-sidebar-mode.ts";
import {
  directoryFilter$,
  directorySearch$,
  editDirectory$,
  searchDirectory$,
  type DirectoryFilter,
} from "../../signals/okou-page/workspace-directory.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  replaceSidebarSection$,
  sidebarSection$,
} from "../../signals/route.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ProjectCreateButton } from "../projects/project-row.tsx";
import { OrgSwitcher } from "./org-switcher.tsx";
import {
  AccountDropdownContainer,
  MacUpdateReminder,
  SidebarChats,
  ThreeColumnChatListToggle,
} from "./sidebar.tsx";
import {
  ChatThreadsListMenu,
  useChatThreadsFilterLabel,
} from "./sidebar-threads.tsx";
import { WorkspaceDirectory } from "./workspace-directory.tsx";

const icons = Object.freeze({
  chats: MessageCircle,
  connectors: Plug,
  devices: Monitor,
  artifacts: Package,
});

function SidebarSwitches() {
  const { t } = useTranslation();
  const section = useGet(sidebarSection$);
  const select = useSet(replaceSidebarSection$);
  const labels = {
    chats: t(($) => {
      return $.appShell.pwaNavigation.chats;
    }),
    connectors: t(($) => {
      return $.appShell.sidebar.navigation.connectors;
    }),
    devices: t(($) => {
      return $.computers.devices;
    }),
    artifacts: t(($) => {
      return $.appShell.sidebar.navigation.artifacts;
    }),
  };
  return (
    <nav
      className="flex min-w-0 items-center gap-0.5"
      aria-label={t(($) => {
        return $.appShell.sidebar.ariaLabel;
      })}
    >
      {sidebarSections.map((key, index) => {
        const Icon = icons[key];
        const selected = section === key;
        return (
          <Button
            key={key}
            type="button"
            variant="quiet"
            size={selected ? "sm" : "icon-sm"}
            iconSize="md"
            className={cn(
              "text-muted-foreground",
              selected
                ? "min-w-0 shrink gap-1 bg-state-selected px-2 text-foreground"
                : "shrink-0",
            )}
            aria-pressed={selected}
            aria-label={labels[key]}
            aria-keyshortcuts={"Alt+" + String(index + 1)}
            showTooltip={!selected}
            tooltipSide="bottom"
            onKeyDown={(event) => {
              const target =
                event.key === "Home"
                  ? 0
                  : event.key === "End"
                    ? 3
                    : event.key === "ArrowRight"
                      ? (index + 1) % 4
                      : event.key === "ArrowLeft"
                        ? (index + 3) % 4
                        : null;
              if (target === null) {
                return;
              }
              event.preventDefault();
              const next =
                event.currentTarget.parentElement?.querySelectorAll("button")[
                  target
                ];
              next?.focus();
              next?.click();
            }}
            onClick={() => {
              return select(key);
            }}
          >
            <Icon />
            {selected && <span className="truncate">{labels[key]}</span>}
          </Button>
        );
      })}
    </nav>
  );
}

function SidebarSearch({ section }: { readonly section: SidebarSection }) {
  const { t } = useTranslation();
  const open = useSet(openThreeColumnSearchDialog$);
  const search = useGet(directorySearch$);
  const update = useSet(searchDirectory$);
  const page = useGet(pageSignal$);
  const labels = {
    chats: t(($) => {
      return $.appShell.sidebar.searchWorkspace;
    }),
    connectors: t(($) => {
      return $.appShell.sidebar.workspace.searchConnectors;
    }),
    devices: t(($) => {
      return $.remoteDevices.find;
    }),
    artifacts: t(($) => {
      return $.artifacts.library.search;
    }),
  };
  const shortcut =
    section === "chats"
      ? GLOBAL_KEYBOARD_SHORTCUTS.searchWorkspace
      : { binding: "mod+k", ariaKeyShortcuts: "Control+k Meta+k" };
  const keys = (
    <span className="pointer-events-none flex shrink-0 gap-0.5" aria-hidden>
      {getShortcutParts(shortcut.binding).map((part) => {
        return <Kbd key={part}>{part}</Kbd>;
      })}
    </span>
  );
  if (section === "chats") {
    return (
      <Button
        variant="quiet"
        type="button"
        onClick={() => {
          return open();
        }}
        aria-keyshortcuts={shortcut.ariaKeyShortcuts}
        aria-label={labels.chats}
        className="w-full justify-start gap-2 rounded-lg bg-state-hover px-2.5 text-sm font-normal text-muted-foreground hover:bg-state-selected"
      >
        <Search />
        <span className="min-w-0 flex-1 truncate text-left">
          {labels.chats}
        </span>
        {keys}
      </Button>
    );
  }
  return (
    <div className="relative flex items-center text-muted-foreground">
      <Search className="pointer-events-none absolute left-2.5" size={16} />
      <Input
        type="search"
        data-workspace-directory-search=""
        autoComplete="off"
        className="border-transparent bg-state-hover pl-9 pr-14 hover:bg-state-selected focus:bg-input"
        placeholder={labels[section]}
        aria-label={labels[section]}
        aria-keyshortcuts={shortcut.ariaKeyShortcuts}
        value={search}
        onChange={(event) => {
          return detach(
            update(event.currentTarget.value, page),
            Reason.DomCallback,
          );
        }}
        onKeyDown={(event) => {
          if (event.key === "Enter" && !event.nativeEvent.isComposing) {
            event.currentTarget
              .closest("aside")
              ?.querySelector<HTMLButtonElement>("[data-directory-item]")
              ?.click();
          }
        }}
      />
      <div className="absolute right-1.5">
        {search ? (
          <Button
            type="button"
            variant="quiet"
            size="icon-sm"
            aria-label={t(($) => {
              return $.artifacts.library.clearSearch;
            })}
            onClick={() => {
              return detach(update("", page), Reason.DomCallback);
            }}
          >
            <X />
          </Button>
        ) : (
          keys
        )}
      </div>
    </div>
  );
}

const options: Record<
  Exclude<SidebarSection, "chats">,
  readonly DirectoryFilter[]
> = Object.freeze({
  connectors: ["all", "connected", "attention", "available"],
  devices: ["all", "online", "offline"],
  artifacts: ["all", "today", "yesterday", "earlier"],
} as const);

function useFilterLabels() {
  const { t } = useTranslation();
  return {
    all: t(($) => {
      return $.chat.sidebar.all;
    }),
    connected: t(($) => {
      return $.connectors.accounts.connected;
    }),
    available: t(($) => {
      return $.appShell.sidebar.workspace.notConnected;
    }),
    attention: t(($) => {
      return $.appShell.sidebar.workspace.attention;
    }),
    online: t(($) => {
      return $.remoteDevices.online;
    }),
    offline: t(($) => {
      return $.remoteDevices.offline;
    }),
    today: t(($) => {
      return $.artifacts.library.today;
    }),
    yesterday: t(($) => {
      return $.artifacts.library.yesterday;
    }),
    earlier: t(($) => {
      return $.appShell.sidebar.workspace.earlier;
    }),
  };
}

function ActiveDirectoryFilter() {
  const filter = useGet(directoryFilter$);
  const edit = useSet(editDirectory$);
  const labels = useFilterLabels();
  return filter === "all" ? null : (
    <Button
      variant="quiet"
      size="xs"
      className="ml-3 self-start bg-state-selected"
      onClick={() => {
        edit({ filter: "all" });
      }}
    >
      {labels[filter]}
      <X />
    </Button>
  );
}

function DirectoryFilters({
  section,
}: {
  readonly section: Exclude<SidebarSection, "chats">;
}) {
  const { t } = useTranslation();
  const filter = useGet(directoryFilter$);
  const edit = useSet(editDirectory$);
  const labels = useFilterLabels();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            type="button"
            variant="quiet"
            size="icon-sm"
            iconSize="md"
            showTooltip
            aria-label={t(($) => {
              return $.chat.sidebar.filter;
            })}
            className={cn(filter !== "all" && "bg-state-selected text-primary")}
          />
        }
      >
        <ListFilter />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">
        {options[section].map((value) => {
          return (
            <DropdownMenuItem
              key={value}
              onClick={() => {
                return edit({ filter: value });
              }}
            >
              <span className="flex-1">{labels[value]}</span>
              {filter === value && <Check size={16} />}
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function ChatFilter() {
  const label = useChatThreadsFilterLabel();
  const clear = useSet(showChatThreadInbox$);
  return label ? (
    <Button
      variant="quiet"
      className="ml-3 self-start"
      size="xs"
      onClick={() => {
        return clear();
      }}
    >
      {label}
      <X />
    </Button>
  ) : null;
}

export function WorkspaceSidebar() {
  const { t } = useTranslation();
  const section = useGet(sidebarSection$);
  const member = useGet(authenticatedSessionKey$);
  const route = useGet(activeRoute$);
  return (
    <aside className="flex h-full min-w-0 flex-1 flex-col bg-workspace-canvas-recessed text-nav-copy mac-window:[&_:is(a,img):not([draggable=true])]:[-webkit-user-drag:none]">
      <div className="flex h-14 shrink-0 items-center gap-2 px-3 mac-window:[app-region:drag] mac-control:[app-region:no-drag]">
        <div className="min-w-0 flex-1">
          <OrgSwitcher />
        </div>
        <ThreeColumnChatListToggle
          hidden={false}
          showTooltip
          aria-label={t(($) => {
            return $.appShell.sidebar.workspace.hide;
          })}
        />
      </div>
      <div className="px-3">
        <SidebarSearch section={section} />
      </div>
      <div className="flex shrink-0 items-center justify-between gap-1 px-2 py-2">
        <SidebarSwitches />
        <div className="flex shrink-0 items-center">
          {section === "chats" ? (
            <>
              <ProjectCreateButton />
              <ChatThreadsListMenu />
            </>
          ) : (
            <DirectoryFilters section={section} />
          )}
        </div>
      </div>
      {section === "chats" ? (
        <>
          <ChatFilter />
          <SidebarChats />
        </>
      ) : (
        <>
          <ActiveDirectoryFilter />
          <WorkspaceDirectory
            key={String(member) + section + String(route)}
            section={section}
          />
        </>
      )}
      <footer className="flex shrink-0 items-center gap-1 border-t border-divider px-3 py-2">
        <MacUpdateReminder />
        <AccountDropdownContainer expanded />
      </footer>
    </aside>
  );
}
