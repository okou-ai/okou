import {
  Button,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
  Kbd,
  TooltipHint,
  getShortcutLabel,
  getShortcutParts,
} from "@okouai/ui";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import {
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
  type WorkspaceSection,
} from "../../signals/okou-page/workspace-sidebar-mode.ts";
import {
  directoryFilter$,
  directoryCategory$,
  directoryAscending$,
  setDirectoryOption$,
  sidebarBuiltins$,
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
import { WorkspaceCreateMenu } from "./workspace-create-menu.tsx";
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
import { mobileChatViewport$ } from "../../signals/okou-page/pwa-navigation.ts";
import { PwaChatListPage } from "./pwa-chat-list-page.tsx";
import { PwaBackToParent, usePwaLabels } from "./pwa-navigation.tsx";
import { useCategoryOptions } from "../artifacts-page/artifact-categories.ts";
import { connectorCategoryLabels } from "./components/settings/connector-category-labels.ts";
import { WorkflowSidebar } from "../workflows-page/workflow-directory-page.tsx";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import { WorkspaceConnectorPicker } from "./workspace-connector-picker.tsx";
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
        "relative isolate hidden min-w-0 max-w-full items-center justify-self-start gap-0.5 md:flex [--step:2.125rem] @max-[16.5rem]:[--step:1.75rem] [--icon-slot:calc(var(--step)-0.125rem)]",
        section !== "workflows" &&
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
    <span
      className="pointer-events-none hidden shrink-0 gap-0.5 md:flex"
      aria-hidden
    >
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
            "border-transparent bg-state-hover md:pr-14 hover:bg-state-selected focus:bg-input",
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
    favorites: t(($) => {
      return $.artifacts.favorites.title;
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

function CategoryMenu({
  label,
  options,
}: {
  readonly label: string;
  readonly options: readonly { value: string; label: string }[];
}) {
  const category = useGet(directoryCategory$) ?? "all";
  const update = useSet(setDirectoryOption$);
  return (
    <DropdownMenuSub>
      <DropdownMenuSubTrigger>{label}</DropdownMenuSubTrigger>
      <DropdownMenuSubContent>
        {options.map((option) => {
          return (
            <DropdownMenuItem
              key={option.value}
              onClick={() => {
                update("sb_category", option.value);
              }}
            >
              <span className="flex-1">{option.label}</span>
              {category === option.value && <Check size={16} />}
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

function ConnectorCategories() {
  const { t } = useTranslation();
  const items = useLastResolved(sidebarBuiltins$);
  const { categories } = connectorCategoryLabels(
    (items ?? []).map((item) => {
      return item.category;
    }),
  );
  const options = categories.map(({ id, menuLabel }) => {
    return {
      value: id,
      label: menuLabel,
    };
  });
  return (
    <CategoryMenu
      label={t(($) => {
        return $.connectors.catalog.filterCategory;
      })}
      options={[
        {
          value: "all",
          label: t(($) => {
            return $.chat.sidebar.all;
          }),
        },
        ...options,
      ]}
    />
  );
}

function ArtifactOptions() {
  const { t } = useTranslation();
  const options = useCategoryOptions();
  const ascending = useGet(directoryAscending$);
  const update = useSet(setDirectoryOption$);
  const filter = useGet(directoryFilter$);
  return (
    <>
      <CategoryMenu
        label={t(($) => {
          return $.artifacts.library.type;
        })}
        options={options}
      />
      {filter !== "favorites" && (
        <DropdownMenuItem
          onClick={() => {
            update("sb_direction", ascending ? null : "asc");
          }}
        >
          {ascending
            ? t(($) => {
                return $.artifacts.library.sortDescending;
              })
            : t(($) => {
                return $.artifacts.library.sortAscending;
              })}
        </DropdownMenuItem>
      )}
    </>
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
  const category = useGet(directoryCategory$);
  const ascending = useGet(directoryAscending$);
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
            className={cn(
              "max-md:size-11",
              (filter !== "all" || category || ascending) &&
                "bg-state-selected text-primary",
            )}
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
        {section !== "devices" && <DropdownMenuSeparator />}
        {section === "connectors" && <ConnectorCategories />}
        {section === "artifacts" && <ArtifactOptions />}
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

function DirectoryHeading({ section }: { readonly section: WorkspaceSection }) {
  const labels = usePwaLabels();
  return (
    <div className="flex min-h-12 shrink-0 items-center gap-2 px-3 md:hidden">
      {section === "workflows" && <PwaBackToParent />}
      <h1 className="min-w-0 flex-1 truncate font-semibold">
        {labels[section]}
      </h1>
    </div>
  );
}

export function WorkspaceSidebar() {
  const { t } = useTranslation();
  const section = useGet(sidebarSection$);
  const titlebar = useGet(macWorkspaceTitlebar$);
  const mobile = useGet(mobileChatViewport$);
  // Touch rows have their own virtual geometry and scroll anchor.
  if (mobile && section === "chats") {
    return (
      <div className="min-w-0 flex-1">
        <PwaChatListPage />
      </div>
    );
  }
  return (
    <aside
      data-testid={section === "chats" ? "chat-list-column" : undefined}
      className="flex h-full min-w-0 flex-1 flex-col bg-background md:bg-workspace-canvas-recessed text-nav-copy mac-window:[&_:is(a,img):not([draggable=true])]:[-webkit-user-drag:none]"
    >
      <div
        className={cn(
          "hidden md:flex h-14 shrink-0 items-center gap-2 px-3 mac-window:[app-region:drag] mac-control:[app-region:no-drag]",
          titlebar && "pl-[max(0.75rem,env(titlebar-area-x,0px))]",
        )}
      >
        <ThreeColumnChatListToggle
          hidden={false}
          showTooltip
          aria-label={t(($) => {
            return $.appShell.sidebar.workspace.hide;
          })}
        />
        <div className="min-w-0 flex-1">{!titlebar && <OrgSwitcher />}</div>
        {!mobile && <WorkspaceCreateMenu />}
      </div>
      <DirectoryHeading section={section} />
      <div
        className={cn(
          "@container grid shrink-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-1 px-3 pb-2 md:gap-y-2 md:px-2",
          section === "workflows" && "max-md:hidden",
        )}
      >
        {section !== "workflows" && (
          <div className="min-w-0 md:col-span-2 md:px-1">
            <SidebarSearch section={section} />
          </div>
        )}
        <SidebarSwitches />
        <div
          className={cn(
            "flex shrink-0 items-center justify-end overflow-clip [overflow-clip-margin:0.25rem] motion-safe:transition-[width] motion-safe:duration-200 motion-safe:ease-[ease-out]",
            section === "artifacts"
              ? "w-11 md:w-8"
              : section === "workflows"
                ? "w-0"
                : section === "chats"
                  ? "w-8"
                  : "w-[5.5rem] md:w-16",
          )}
        >
          {section === "chats" ? (
            <ChatThreadsListMenu />
          ) : (
            <>
              {section === "connectors" && <WorkspaceConnectorPicker />}
              {section === "devices" && (
                <AddNodeDialog
                  iconOnly
                  trigger={
                    <Button
                      id="remote-directory-add"
                      className="max-md:size-11"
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
              {section !== "workflows" && (
                <DirectoryFilters section={section} />
              )}
            </>
          )}
        </div>
      </div>
      {section === "workflows" ? (
        <>
          <h2 className="hidden px-3 pb-2 font-semibold md:block">
            {t(($) => {
              return $.appShell.sidebar.workspace.skills;
            })}
          </h2>
          <WorkflowSidebar />
        </>
      ) : section === "chats" ? (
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
      <footer className="hidden md:flex shrink-0 items-center gap-1 border-t border-divider px-3 py-2">
        <AccountDropdownContainer expanded />
      </footer>
    </aside>
  );
}
