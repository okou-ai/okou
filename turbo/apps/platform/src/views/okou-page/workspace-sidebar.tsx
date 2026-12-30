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
import { Check, ListFilter, Monitor, Package, Plug, X } from "lucide-react";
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
  sidebarDrawerOpen$,
  shouldHandleShortcutPress,
} from "../../signals/okou-page/nav.ts";
import { SearchField, SearchFieldIcon } from "./search-field.tsx";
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
import {
  SIDEBAR_ADD_CLASS,
  SIDEBAR_ICON_SLOT_CLASS,
  SIDEBAR_INSET_CLASS,
  SIDEBAR_SEARCH_CLASS,
} from "./sidebar-surface.ts";

const icons = Object.freeze({
  chats: OkouLogomark,
  devices: Monitor,
  connectors: Plug,
  artifacts: Package,
});

// Inset the highlight by the collapsed switches on each side. The first
// slot stays full size and compact rows only have gaps beside the selection.
const selectionInsets = Object.freeze({
  chats: "before:left-0 before:right-[calc(var(--end)+2*var(--step))]",
  devices: "before:left-(--start) before:right-[calc(var(--end)+var(--step))]",
  connectors:
    "before:left-[calc(var(--start)+var(--step))] before:right-(--end)",
  artifacts: "before:left-[calc(var(--start)+2*var(--step))] before:right-0",
});

const switchMotion = "motion-safe:duration-200 motion-safe:ease-[ease-out]";

function SwitchLabel({
  label,
  selected,
}: {
  readonly label: string;
  readonly selected: boolean;
}) {
  // Keep the intrinsic width available while collapsing. Show an ellipsis
  // only if the label still overflows once the switch has opened.
  return (
    <span
      className={cn(
        "grid min-w-0 overflow-hidden text-left motion-safe:transition-[grid-template-columns,opacity,visibility]",
        switchMotion,
        selected
          ? "grid-cols-[minmax(0,1fr)]"
          : "invisible grid-cols-[minmax(0,0fr)] opacity-0",
      )}
    >
      <span
        className={cn(
          "truncate pr-2.5 mask-r-from-[calc(100%-0.625rem)]",
          selected
            ? "motion-safe:transition-[text-overflow] motion-safe:transition-discrete motion-safe:delay-200 motion-safe:duration-0"
            : "text-clip",
        )}
      >
        {label}
      </span>
    </span>
  );
}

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
  return (
    <nav
      className={cn(
        "relative isolate hidden min-w-0 max-w-full items-center justify-self-start md:flex @2xs:gap-0.5",
        "[--start:2.125rem] [--step:var(--start)] [--end:var(--step)] @max-2xs:[--step:1.5rem] @max-2xs:[--end:1.625rem]",
        section !== "workflows" && [
          "before:pointer-events-none before:absolute before:inset-y-0 before:-z-10 before:rounded-lg before:bg-state-selected",
          "motion-safe:before:transition-[left,right] motion-safe:before:duration-200 motion-safe:before:ease-[ease-out]",
          selectionInsets[section],
        ],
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
              "justify-start gap-0 px-0 transition-none motion-safe:transition-[color,margin]",
              switchMotion,
              selected &&
                "text-foreground hover:bg-transparent active:bg-transparent @max-2xs:not-first:ml-0.5 @max-2xs:not-last:mr-0.5",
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
            <span
              className={cn(
                SIDEBAR_ICON_SLOT_CLASS,
                "motion-safe:transition-[width]",
                switchMotion,
                !selected && index !== 0 && "@max-2xs:w-6",
              )}
            >
              <Icon />
            </span>
            <SwitchLabel label={labels[key]} selected={selected} />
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
      className="pointer-events-none absolute inset-y-0 right-1.5 hidden items-center gap-0.5 text-muted-foreground md:flex"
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
        className={cn(SIDEBAR_SEARCH_CLASS, "w-full justify-start font-normal")}
      >
        <SearchFieldIcon className={SIDEBAR_ICON_SLOT_CLASS} />
        <span className="truncate">{labels.chats}</span>
        {keys}
      </Button>
    );
  }
  return (
    <div className="relative">
      <SearchField
        id="workspace-directory-search"
        iconSlotClassName={SIDEBAR_ICON_SLOT_CLASS}
        type="search"
        label={labels[section]}
        value={search}
        onChange={(value) => {
          update(value, page);
        }}
        inputProps={{
          autoComplete: "off",
          "aria-keyshortcuts": shortcut.ariaKeyShortcuts,
          className: cn(
            SIDEBAR_SEARCH_CLASS,
            "focus:bg-input focus:inset-ring focus:inset-ring-primary",
          ),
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
      {!search && keys}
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

export function WorkspaceSidebarHeader({
  pinned = false,
  hidden = false,
}: {
  readonly pinned?: boolean;
  readonly hidden?: boolean;
}) {
  const { t } = useTranslation();
  const titlebar = useGet(macWorkspaceTitlebar$);
  const mobile = useGet(mobileChatViewport$);
  return (
    <div
      className={cn(
        SIDEBAR_INSET_CLASS,
        "hidden md:flex shrink-0 items-center gap-2 mac-window:[app-region:drag] mac-control:[app-region:no-drag]",
        titlebar ? "h-12 justify-between" : "h-14",
        pinned &&
          "absolute top-0 inset-x-0 z-1 min-w-max gap-1 [&_a]:[-webkit-user-drag:none]",
        titlebar && "pl-[max(0.75rem,env(titlebar-area-x,0px))]",
      )}
    >
      <ThreeColumnChatListToggle
        hidden={hidden}
        showTooltip
        aria-label={
          hidden
            ? t(($) => {
                return $.appShell.sidebar.workspace.open;
              })
            : t(($) => {
                return $.appShell.sidebar.workspace.hide;
              })
        }
      />
      {!titlebar && (
        <div className="min-w-0 flex-1">
          <OrgSwitcher sidebar />
        </div>
      )}
      {!mobile && <WorkspaceCreateMenu />}
    </div>
  );
}

export function WorkspaceSidebar() {
  const { t } = useTranslation();
  const section = useGet(sidebarSection$);
  const titlebar = useGet(macWorkspaceTitlebar$);
  const mobile = useGet(mobileChatViewport$);
  const drawer = useGet(sidebarDrawerOpen$);
  const pinned = titlebar && !drawer;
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
      className={cn(
        "flex h-full min-w-0 flex-1 flex-col bg-background md:bg-workspace-canvas-recessed text-nav-copy mac-window:[&_:is(a,img):not([draggable=true])]:[-webkit-user-drag:none]",
        pinned && "min-w-(--chat-list-width) pt-12",
      )}
    >
      {!pinned && <WorkspaceSidebarHeader />}
      <DirectoryHeading section={section} />
      <div
        className={cn(
          SIDEBAR_INSET_CLASS,
          "@container grid shrink-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-1 pb-2 md:gap-y-2",
          section === "workflows" && "max-md:hidden",
        )}
      >
        {section !== "workflows" && (
          <div className="min-w-0 md:col-span-2">
            <SidebarSearch section={section} />
          </div>
        )}
        <SidebarSwitches />
        <div className="flex shrink-0 items-center">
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
                      className={SIDEBAR_ADD_CLASS}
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
      <footer
        className={cn(
          SIDEBAR_INSET_CLASS,
          "mt-auto hidden md:flex shrink-0 items-center gap-1 border-t border-divider py-2",
        )}
      >
        <AccountDropdownContainer expanded />
      </footer>
    </aside>
  );
}
