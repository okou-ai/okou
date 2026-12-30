import {
  Button,
  cn,
  DialogTrigger,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
  Kbd,
  getShortcutParts,
} from "@okouai/ui";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import {
  Check,
  Ellipsis,
  ListFilter,
  Monitor,
  Package,
  Plug,
  Plus,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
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
import { SearchField, SearchFieldIcon } from "./search-field.tsx";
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
      className="hidden min-w-0 max-w-full items-center justify-self-start md:flex @2xs:gap-0.5"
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
            size="sm"
            iconSize="md"
            className={cn(
              "gap-0 px-0 transition-none",
              selected
                ? "min-w-0 bg-state-selected pr-1.5 text-foreground hover:bg-state-selected"
                : "shrink-0",
            )}
            aria-pressed={selected}
            aria-label={labels[key]}
            aria-keyshortcuts={"Alt+" + String(index + 1)}
            showTooltip
            tooltipSide="bottom"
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
                index !== 0 && "@max-2xs:w-6",
              )}
            >
              <Icon />
            </span>
            {selected && <span className="truncate">{labels[key]}</span>}
          </Button>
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

type DirectorySection = Exclude<SidebarSection, "chats">;

function DirectoryFilterItems({
  section,
}: {
  readonly section: DirectorySection;
}) {
  const filter = useGet(directoryFilter$);
  const setFilter = useSet(filterDirectory$);
  const labels = useFilterLabels();
  return (
    <>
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
    </>
  );
}

function DirectoryActions({ section }: { readonly section: DirectorySection }) {
  const { t } = useTranslation();
  const filter = useGet(directoryFilter$);
  const category = useGet(directoryCategory$);
  const ascending = useGet(directoryAscending$);
  const addLabel =
    section === "artifacts"
      ? null
      : t(($) => {
          return section === "connectors"
            ? $.appShell.sidebar.workspace.addConnector
            : $.computers.connect;
        });
  const active =
    (filter !== "all" || category || ascending) &&
    "bg-state-selected text-primary";
  // The menu is portaled outside the toolbar container. Use the trigger's
  // payload to include Add only when the compact menu opened it. The dialog
  // stays mounted after its menu item disappears.
  const controls = (
    <>
      {addLabel && (
        <DialogTrigger
          render={
            <Button
              variant="quiet"
              size="icon-sm"
              iconSize="md"
              showTooltip
              tooltipSide="bottom"
              aria-label={addLabel}
              className="max-md:size-11 md:@max-3xs:hidden"
            />
          }
        >
          <Plus aria-hidden />
        </DialogTrigger>
      )}
      <DropdownMenu>
        {({ payload }) => {
          return (
            <>
              <DropdownMenuTrigger
                render={
                  <Button
                    variant="quiet"
                    size="icon-sm"
                    iconSize="md"
                    showTooltip
                    aria-label={t(($) => {
                      return $.chat.sidebar.filter;
                    })}
                    className={cn(
                      active,
                      "max-md:size-11",
                      addLabel && "md:@max-3xs:hidden",
                    )}
                  />
                }
              >
                <ListFilter />
              </DropdownMenuTrigger>
              {addLabel && (
                <DropdownMenuTrigger
                  payload="more"
                  render={
                    <Button
                      variant="quiet"
                      size="icon-sm"
                      iconSize="md"
                      showTooltip
                      aria-label={t(($) => {
                        return $.settings.shared.moreOptions;
                      })}
                      className={cn(active, "max-md:hidden @3xs:hidden")}
                    />
                  }
                >
                  <Ellipsis />
                </DropdownMenuTrigger>
              )}
              <DropdownMenuContent align="end">
                {payload === "more" && (
                  <>
                    <DropdownMenuItem nativeButton render={<DialogTrigger />}>
                      <Plus aria-hidden />
                      {addLabel}
                    </DropdownMenuItem>
                    <DropdownMenuSeparator />
                  </>
                )}
                <DirectoryFilterItems section={section} />
              </DropdownMenuContent>
            </>
          );
        }}
      </DropdownMenu>
    </>
  );
  if (section === "connectors") {
    return <WorkspaceConnectorPicker>{controls}</WorkspaceConnectorPicker>;
  }
  if (section === "devices") {
    return <AddNodeDialog>{controls}</AddNodeDialog>;
  }
  return controls;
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
          SIDEBAR_INSET_CLASS,
          "hidden h-14 md:flex shrink-0 items-center gap-2 mac-window:[app-region:drag] mac-control:[app-region:no-drag]",
        )}
      >
        <div className="min-w-0 flex-1">
          {!titlebar && <OrgSwitcher sidebar />}
        </div>
        <ThreeColumnChatListToggle
          hidden={false}
          showTooltip
          aria-label={t(($) => {
            return $.appShell.sidebar.workspace.hide;
          })}
        />
      </div>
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
            <>
              <ProjectCreateButton />
              <ChatThreadsListMenu />
            </>
          ) : (
            section !== "workflows" && <DirectoryActions section={section} />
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
