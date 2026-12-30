import {
  Button,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  Kbd,
  TooltipHint,
  getShortcutLabel,
  getShortcutParts,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  ArrowUpRight,
  Check,
  ListFilter,
  Monitor,
  Package,
  Plug,
  Search,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { IN_VITEST } from "../../env.ts";
import { sidebarSectionShortcuts } from "../../lib/global-keyboard-shortcuts.ts";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";
import { ASSISTANT_NAME } from "../../signals/branding.ts";
import { showChatThreadInbox$ } from "../../signals/okou-page/chat-thread-filter-selection.ts";
import { openThreeColumnSearchDialog$ } from "../../signals/okou-page/sidebar-state.ts";
import {
  sidebarSections,
  type SidebarSection,
} from "../../signals/okou-page/workspace-sidebar-mode.ts";
import {
  directoryFilter$,
  directorySearch$,
  filterDirectory$,
  searchDirectory$,
  directoryFilters,
} from "../../signals/okou-page/workspace-directory.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  macWorkspaceTitlebar$,
  shouldHandleShortcutPress,
} from "../../signals/okou-page/nav.ts";
import { SearchField } from "./search-field.tsx";
import {
  replaceSidebarSection$,
  sidebarSection$,
} from "../../signals/route.ts";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import { ProjectCreateButton } from "../projects/project-row.tsx";
import { OrgSwitcher } from "./org-switcher.tsx";
import {
  AccountDropdownContainer,
  SidebarChats,
  ThreeColumnChatListToggle,
} from "./sidebar.tsx";
import {
  ChatThreadsListMenu,
  useChatThreadsFilterLabel,
} from "./sidebar-threads.tsx";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import { WorkspaceConnectorPicker } from "./workspace-connector-picker.tsx";
import { Link } from "../router/link.tsx";
import { ROUTES } from "../../signals/route-paths.ts";
import { WorkspaceDirectory } from "./workspace-directory.tsx";

const icons = Object.freeze({
  chats: OkouLogomark,
  devices: Monitor,
  connectors: Plug,
  artifacts: Package,
});

function SidebarSwitches() {
  const { t } = useTranslation();
  const section = useGet(sidebarSection$);
  const select = useSet(replaceSidebarSection$);
  const labels = {
    chats: ASSISTANT_NAME,
    devices: t(($) => {
      return $.agentContext.activity.computers;
    }),
    connectors: t(($) => {
      return $.agentContext.activity.connectors;
    }),
    artifacts: t(($) => {
      return $.artifacts.sidebar.singularTitle;
    }),
  };
  // Three collapsed buttons and their gaps leave exactly the width of the
  // selection, even while one label is closing and the next is opening.
  return (
    <nav
      className={cn(
        "relative isolate flex min-w-0 items-center gap-0.5 [--step:2.125rem] @max-[16.5rem]:[--step:1.75rem] [--icon-slot:calc(var(--step)-0.125rem)]",
        "before:pointer-events-none before:absolute before:inset-y-0 before:left-0 before:-z-10 before:w-[calc(100%-3*var(--step))] before:rounded-lg before:bg-state-selected",
        "has-[button:nth-of-type(2)[aria-pressed=true]]:before:translate-x-(--step)",
        "has-[button:nth-of-type(3)[aria-pressed=true]]:before:translate-x-[calc(2*var(--step))]",
        "has-[button:nth-of-type(4)[aria-pressed=true]]:before:translate-x-[calc(3*var(--step))]",
        "motion-safe:before:transition-[translate] motion-safe:before:duration-200 motion-safe:before:ease-[ease-out]",
      )}
      aria-label={t(($) => {
        return $.appShell.sidebar.ariaLabel;
      })}
    >
      {sidebarSections.map((key, index) => {
        const Icon = icons[key];
        const selected = section === key;
        const shortcut = sidebarSectionShortcuts(index);
        const trigger = (
          <Button
            type="button"
            variant="quiet"
            size="sm"
            iconSize="md"
            className={cn(
              "grid min-w-(--icon-slot) shrink justify-start justify-items-center gap-0 overflow-hidden px-0 @max-[16.5rem]:text-[13px]",
              "grid-cols-[var(--icon-slot)_minmax(0,0fr)] aria-pressed:grid-cols-[var(--icon-slot)_minmax(0,1fr)]",
              selected &&
                "text-foreground hover:bg-transparent active:bg-transparent",
              "transition-none motion-safe:transition-[grid-template-columns,color] motion-safe:duration-200 motion-safe:ease-[ease-out]",
            )}
            aria-pressed={selected}
            aria-label={labels[key]}
            aria-keyshortcuts={shortcut.ariaKeyShortcuts}
            onKeyDown={(event) => {
              if (
                event.altKey ||
                event.metaKey ||
                event.ctrlKey ||
                event.shiftKey
              ) {
                return;
              }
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
              // Only plain navigation keys move focus and select the next section.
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
            <span
              className={cn(
                "min-w-0 justify-self-stretch overflow-hidden pe-1.5 text-left mask-r-from-[calc(100%-0.375rem)]",
                !selected && "invisible",
              )}
            >
              {labels[key]}
            </span>
          </Button>
        );
        return (
          <TooltipHint
            key={key}
            render={trigger}
            side="bottom"
            role="tooltip"
            delay={IN_VITEST ? 0 : 200}
          >
            {labels[key]}
            {shortcut.desktop && (
              <kbd className="ms-2 font-sans opacity-70">
                {getShortcutLabel(shortcut.desktop)}
              </kbd>
            )}
          </TooltipHint>
        );
      })}
    </nav>
  );
}

function SidebarSearch({ section }: { readonly section: SidebarSection }) {
  const shortcuts = useGet(shortcuts$);
  const { t } = useTranslation();
  const open = useSet(openThreeColumnSearchDialog$);
  const search = useGet(directorySearch$);
  const update = useSet(searchDirectory$);
  const page = useGet(pageSignal$);
  const labels = {
    chats: t(($) => {
      return $.appShell.sidebar.workspace.searchChats;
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
  const shortcut = shortcuts.searchSidebar;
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
    <div className="relative">
      <SearchField
        id="workspace-directory-search"
        type="search"
        label={labels[section]}
        value={search}
        onChange={(value) => {
          update(value, page);
        }}
        inputProps={{
          autoComplete: "off",
          "aria-keyshortcuts": shortcut.ariaKeyShortcuts,
          className:
            "border-transparent bg-state-hover pr-14 hover:bg-state-selected focus:bg-input",
          onKeyDown: (event) => {
            if (
              event.key === "Enter" &&
              shouldHandleShortcutPress(event.nativeEvent)
            ) {
              event.currentTarget
                .closest("aside")
                ?.querySelector<HTMLButtonElement>("[data-directory-item]")
                ?.click();
            }
          },
        }}
      />
      {!search && (
        <div className="pointer-events-none absolute right-1.5 top-1/2 -translate-y-1/2 text-muted-foreground">
          {keys}
        </div>
      )}
    </div>
  );
}

function useFilterLabels() {
  const { t } = useTranslation();
  return {
    all: t(($) => {
      return $.chat.sidebar.all;
    }),
    connected: t(($) => {
      return $.connectors.accounts.connected;
    }),
    custom: t(($) => {
      return $.connectors.catalog.directory.custom;
    }),
    mine: t(($) => {
      return $.computers.mine;
    }),
    shared: t(($) => {
      return $.remoteDevices.sharedWithMe;
    }),
    unpaired: t(($) => {
      return $.appShell.sidebar.workspace.unpaired;
    }),
    favorites: t(($) => {
      return $.artifacts.favorites.title;
    }),
    document: t(($) => {
      return $.artifacts.library.categories.document;
    }),
    presentation: t(($) => {
      return $.artifacts.library.categories.presentation;
    }),
    spreadsheet: t(($) => {
      return $.artifacts.library.categories.spreadsheet;
    }),
    website: t(($) => {
      return $.artifacts.library.categories.website;
    }),
    image: t(($) => {
      return $.artifacts.library.categories.image;
    }),
    video: t(($) => {
      return $.artifacts.library.categories.video;
    }),
    audio: t(($) => {
      return $.artifacts.library.categories.audio;
    }),
    other: t(($) => {
      return $.artifacts.library.categories.other;
    }),
    "shared-thread": t(($) => {
      return $.artifacts.kinds.sharedConversation;
    }),
    updates: t(($) => {
      return $.appShell.sidebar.workspace.updates;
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
  const setFilter = useSet(filterDirectory$);
  const labels = useFilterLabels();
  return filter === "all" ? null : (
    <Button
      variant="quiet"
      size="xs"
      className="ml-3 self-start bg-state-selected"
      onClick={() => {
        setFilter("all");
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
  const setFilter = useSet(filterDirectory$);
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
        {directoryFilters[section].map((value) => {
          return (
            <DropdownMenuItem
              key={value}
              onClick={() => {
                setFilter(value);
              }}
            >
              <span className="flex-1">{labels[value]}</span>
              {filter === value && <Check size={16} />}
            </DropdownMenuItem>
          );
        })}
        {section !== "devices" && (
          <>
            <DropdownMenuSeparator />
            <DropdownMenuItem
              nativeButton={false}
              render={
                <Link
                  pathname={
                    section === "connectors"
                      ? ROUTES.connectors
                      : ROUTES.artifacts
                  }
                />
              }
            >
              <span className="flex-1">
                {t(($) => {
                  return section === "connectors"
                    ? $.connectors.catalog.directory.builtin
                    : $.appShell.panelStart.allArtifacts;
                })}
              </span>
              <ArrowUpRight aria-hidden />
            </DropdownMenuItem>
          </>
        )}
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
  const titlebar = useGet(macWorkspaceTitlebar$);
  return (
    <aside
      data-testid={section === "chats" ? "chat-list-column" : undefined}
      className="flex h-full min-w-0 flex-1 flex-col bg-workspace-canvas-recessed text-nav-copy mac-window:[&_:is(a,img):not([draggable=true])]:[-webkit-user-drag:none]"
    >
      <div className="flex h-14 shrink-0 items-center gap-2 px-3 mac-window:[app-region:drag] mac-control:[app-region:no-drag]">
        <div className="min-w-0 flex-1">{!titlebar && <OrgSwitcher />}</div>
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
      <div className="@container flex shrink-0 items-center justify-between gap-1 px-2 py-2">
        <SidebarSwitches />
        <div
          className={cn(
            "flex shrink-0 items-center justify-end overflow-clip [overflow-clip-margin:0.25rem] motion-safe:transition-[width] motion-safe:duration-200 motion-safe:ease-[ease-out]",
            section === "artifacts" ? "w-8" : "w-16",
          )}
        >
          {section === "chats" ? (
            <>
              <ProjectCreateButton />
              <ChatThreadsListMenu />
            </>
          ) : (
            <>
              {section === "connectors" && <WorkspaceConnectorPicker />}
              {section === "devices" && (
                <AddNodeDialog
                  iconOnly
                  trigger={
                    <Button
                      variant="quiet"
                      size="icon-sm"
                      iconSize="md"
                      showTooltip
                      tooltipSide="bottom"
                      aria-label={t(($) => {
                        return $.computers.connect;
                      })}
                    />
                  }
                />
              )}
              <DirectoryFilters section={section} />
            </>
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
          <WorkspaceDirectory section={section} />
        </>
      )}
      <footer className="flex shrink-0 items-center gap-1 border-t border-divider px-3 py-2">
        <AccountDropdownContainer expanded />
      </footer>
    </aside>
  );
}
