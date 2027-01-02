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
  TooltipHint,
  getShortcutLabel,
} from "@okouai/ui";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import {
  Check,
  ListFilter,
  Monitor,
  Package,
  Plug,
  Plus,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { IN_VITEST } from "../../env.ts";
import {
  numberedShortcutBinding,
  sidebarSectionShortcuts,
} from "../../lib/global-keyboard-shortcuts.ts";
import { openDeviceSetup$ } from "../../signals/device-setup.ts";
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
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  macWorkspaceTitlebar$,
  sidebarDrawerOpen$,
  shouldHandleShortcutPress,
} from "../../signals/okou-page/nav.ts";
import {
  SearchField,
  SearchFieldIcon,
  SidebarSearchShortcut,
} from "./search-field.tsx";
import { sidebarAgentSearchFocused$ } from "../../signals/okou-page/sidebar-agents-split.ts";
import {
  navigateSidebar$,
  sidebarDirection$,
  sidebarSection$,
} from "../../signals/route.ts";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import { WorkspaceCreateMenu } from "./workspace-create-menu.tsx";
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
import { WorkspaceConnectorPicker } from "./workspace-connector-picker.tsx";
import { WorkspaceDirectory } from "./workspace-directory.tsx";
import {
  SIDEBAR_ADD_CLASS,
  SIDEBAR_ICON_SLOT_CLASS,
  SIDEBAR_INSET_CLASS,
  SIDEBAR_SEARCH_CLASS,
  WORKSPACE_SIDEBAR_CLASS,
} from "./sidebar-surface.ts";

const icons = Object.freeze({
  chats: OkouLogomark,
  devices: Monitor,
  connectors: Plug,
  artifacts: Package,
});

// Inset the open tab by the collapsed switches on each side of it.
const tabInsets = Object.freeze({
  chats: "left-0 right-[calc(3*var(--step))]",
  devices: "left-(--start) right-[calc(2*var(--step))]",
  connectors: "left-[calc(var(--start)+var(--step))] right-(--step)",
  artifacts: "left-[calc(var(--start)+2*var(--step))] right-0",
});

const switchMotion = "motion-safe:duration-300 motion-safe:ease-capability";

/**
 * The open tab, cut from the sheet it opens: one shape with two concave feet
 * that slides between the switches, as on the composer's capability tray. It
 * covers the sheet's top hairline for its own width. Under the first switch it
 * is flush with the sheet, which squares that corner in place of the left foot.
 */
function OpenTab({ section }: { readonly section: SidebarSection }) {
  return (
    <span
      aria-hidden
      className={cn(
        // The top border adds exactly one rendered hairline to the tab height,
        // even when WebKit rounds the sheet's border up at the current zoom.
        "pointer-events-none absolute top-0 -z-10 box-content h-full rounded-t-xl border border-b-0 border-border bg-workspace-canvas",
        "motion-safe:transition-[left,right]",
        switchMotion,
        tabInsets[section],
      )}
    >
      {/* Clip one quarter of a bordered circle for each concave foot and fill
          the spandrel behind it with a solid shadow so both curves use the same
          native hairline border rasterization and rounding as the top corners. */}
      <span
        className={cn(
          "absolute right-full bottom-0 size-2.5 overflow-hidden motion-safe:transition-opacity motion-safe:duration-300",
          section === "chats" && "opacity-0",
        )}
      >
        <span className="absolute right-0 bottom-0 size-5 rounded-full border border-border shadow-[10px_10px_0_4px_var(--color-workspace-canvas)]" />
      </span>
      <span className="absolute bottom-0 left-full size-2.5 overflow-hidden">
        <span className="absolute bottom-0 left-0 size-5 rounded-full border border-border shadow-[-10px_10px_0_4px_var(--color-workspace-canvas)]" />
      </span>
    </span>
  );
}

function SwitchLabel({
  label,
  selected,
}: {
  readonly label: string;
  readonly selected: boolean;
}) {
  // Keep the intrinsic width available while collapsing. Show an ellipsis
  // only if the label still overflows once the switch has opened. The label
  // ends as far from the tab's edge as its icon starts: the lead before the
  // switch, then the clear side of the icon's slot.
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
          "truncate pr-[calc(var(--lead)+0.5rem)] mask-r-from-[calc(100%-0.625rem)]",
          selected
            ? "motion-safe:transition-[text-overflow] motion-safe:transition-discrete motion-safe:delay-300 motion-safe:duration-0"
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
  const select = useSet(navigateSidebar$);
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
        "relative isolate hidden h-10 w-fit min-w-0 items-center md:flex",
        // A switch is a 32px slot and the gap before it. The first keeps the
        // full gap at every width, so its icon stays on the rows' axis. The
        // gaps tighten before the longest English label would need an ellipsis.
        "[--start:2.5rem] [--gap:0.5rem] [--step:calc(2rem+var(--gap))] @max-[18.25rem]:[--gap:0.25rem] @max-[17rem]:[--gap:0rem]",
        // The last tab leaves room for its foot and the sheet's corner.
        section === "artifacts" ? "max-w-[calc(100%-1.375rem)]" : "max-w-full",
      )}
      aria-label={t(($) => {
        return $.appShell.sidebar.ariaLabel;
      })}
    >
      {section !== "workflows" && <OpenTab section={section} />}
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
              "ml-(--lead) justify-start gap-0 px-0",
              index === 0 ? "[--lead:0.5rem]" : "[--lead:var(--gap)]",
              selected &&
                "text-foreground hover:bg-transparent active:bg-transparent",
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
                    ? sidebarSections.length - 1
                    : event.key === "ArrowRight"
                      ? (index + 1) % sidebarSections.length
                      : event.key === "ArrowLeft"
                        ? (index + sidebarSections.length - 1) %
                          sidebarSections.length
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
            <span className={SIDEBAR_ICON_SLOT_CLASS}>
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
                {getShortcutLabel(numberedShortcutBinding(shortcut.desktop))}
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
  const agentSearchFocused = useGet(sidebarAgentSearchFocused$);
  const page = useViewSignal();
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
        <SidebarSearchShortcut binding={shortcut.binding} />
      </Button>
    );
  }
  const shortcutActive = section !== "devices" || agentSearchFocused;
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
          "aria-keyshortcuts": shortcutActive
            ? shortcut.ariaKeyShortcuts
            : undefined,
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
                .closest("[data-sidebar-devices], aside")
                ?.querySelector<HTMLButtonElement>("[data-directory-item]")
                ?.click();
            }
          },
        }}
      />
      {shortcutActive && !search && (
        <SidebarSearchShortcut binding={shortcut.binding} />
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
      className="ml-3 self-start bg-state-selected md:mt-1 md:mb-1 md:ml-2"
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
      className="ml-3 self-start md:mt-1 md:mb-1 md:ml-2"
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

export function WorkspaceSidebarToggle({
  hidden,
  className,
}: {
  readonly hidden: boolean;
  readonly className?: string;
}) {
  const { t } = useTranslation();
  return (
    <ThreeColumnChatListToggle
      hidden={hidden}
      className={className}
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
  );
}

export function WorkspaceSidebarHeader({
  pinned = false,
  hidden = false,
}: {
  readonly pinned?: boolean;
  readonly hidden?: boolean;
}) {
  const titlebar = useGet(macWorkspaceTitlebar$);
  const mobile = useGet(mobileChatViewport$);
  const drawer = useGet(sidebarDrawerOpen$);
  return (
    <div
      className={cn(
        SIDEBAR_INSET_CLASS,
        "hidden md:flex shrink-0 items-center justify-between gap-2 mac-window:[app-region:drag] mac-control:[app-region:no-drag]",
        titlebar ? "h-12" : "h-14",
        // Only the controls intercept the resize seam as it passes underneath.
        pinned &&
          "absolute top-0 inset-x-0 z-2 min-w-max gap-1 pointer-events-none *:pointer-events-auto [&_a]:[-webkit-user-drag:none]",
        titlebar && "pl-[max(0.75rem,env(titlebar-area-x,0px))]",
      )}
    >
      {titlebar || drawer ? (
        <WorkspaceSidebarToggle hidden={hidden} />
      ) : (
        <span aria-hidden className={SIDEBAR_ICON_SLOT_CLASS} />
      )}
      {!mobile && <WorkspaceCreateMenu />}
    </div>
  );
}

function SectionHeaderBar({ section }: { readonly section: SidebarSection }) {
  return (
    <div
      className={cn(
        SIDEBAR_INSET_CLASS,
        "shrink-0 pb-2 md:border-b md:border-divider md:pt-2",
      )}
    >
      <div className="@container flex items-center gap-1">
        <div className="@container/search min-w-0 flex-1">
          <SidebarSearch section={section} />
        </div>
        <SectionActions section={section} />
      </div>
    </div>
  );
}

/** The list a switch opens arrives from the side the open tab moved to. */
function SectionContent({ section }: { readonly section: WorkspaceSection }) {
  const { t } = useTranslation();
  const direction = useGet(sidebarDirection$);
  return (
    <div
      data-workspace-sidebar={section}
      className={cn(
        "flex min-h-0 flex-1 flex-col",
        section !== "devices" && "md:pt-1",
        direction && [
          "motion-safe:md:transition-[opacity,translate] motion-safe:md:duration-300 motion-safe:md:ease-capability motion-safe:md:starting:opacity-0",
          direction === "forward"
            ? "motion-safe:md:starting:translate-x-3.5"
            : "motion-safe:md:starting:-translate-x-3.5",
        ],
      )}
    >
      {section === "workflows" ? (
        <>
          <h2 className="hidden px-4 pt-2 pb-2 font-semibold md:block">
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
      ) : section === "devices" ? (
        <WorkspaceDirectory
          section="devices"
          devicesHeader={<SectionHeaderBar section="devices" />}
          devicesFilter={<ActiveDirectoryFilter />}
        />
      ) : (
        <>
          <ActiveDirectoryFilter />
          <WorkspaceDirectory section={section} />
        </>
      )}
    </div>
  );
}

function SectionActions({ section }: { readonly section: SidebarSection }) {
  const { t } = useTranslation();
  const connectDevice = useSet(openDeviceSetup$);
  return (
    <div className="flex shrink-0 items-center">
      {section === "chats" ? (
        <ChatThreadsListMenu />
      ) : (
        <>
          {section === "connectors" && <WorkspaceConnectorPicker />}
          {section === "devices" && (
            <Button
              aria-haspopup="dialog"
              className={SIDEBAR_ADD_CLASS}
              variant="quiet"
              size="icon-sm"
              iconSize="md"
              showTooltip
              tooltipSide="bottom"
              aria-label={t(($) => {
                return $.computers.connect;
              })}
              onClick={() => {
                connectDevice("page");
              }}
            >
              <Plus aria-hidden />
            </Button>
          )}
          <DirectoryFilters section={section} />
        </>
      )}
    </div>
  );
}

export function WorkspaceSidebar() {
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
        "flex h-full min-w-0 flex-1 flex-col bg-background text-nav-copy mac-window:[&_:is(a,img):not([draggable=true])]:[-webkit-user-drag:none]",
        WORKSPACE_SIDEBAR_CLASS,
        // The shell's own margin supplies these two edges when it has one.
        (titlebar || drawer) && "md:pb-2 md:pl-2",
        pinned && "min-w-(--chat-list-width) pt-12",
      )}
    >
      {!pinned && <WorkspaceSidebarHeader />}
      <DirectoryHeading section={section} />
      {/* Older WebKit gives the query container its own stacking context.
          Raise it above the sheet so the tab covers the top border. */}
      <div className="@container z-1 shrink-0">
        <SidebarSwitches />
      </div>
      <div
        data-slot="workspace-sidebar-sheet"
        className={cn(
          "flex min-h-0 flex-1 flex-col md:relative md:overflow-hidden md:rounded-2xl md:bg-workspace-canvas",
          // The outline stays out of layout, so what the sheet holds shares
          // its axes with the header and footer around it.
          "md:after:pointer-events-none md:after:absolute md:after:inset-0 md:after:rounded-[inherit] md:after:border md:after:border-border",
          "motion-safe:md:transition-[border-top-left-radius] motion-safe:md:duration-300 motion-safe:md:ease-capability",
          section === "chats" && "md:rounded-tl-none",
        )}
      >
        {section !== "workflows" && section !== "devices" && (
          <SectionHeaderBar section={section} />
        )}
        <SectionContent key={section} section={section} />
      </div>
      <footer
        className={cn(
          SIDEBAR_INSET_CLASS,
          "hidden md:flex shrink-0 items-center gap-1 pt-2",
        )}
      >
        <AccountDropdownContainer expanded />
      </footer>
    </aside>
  );
}
