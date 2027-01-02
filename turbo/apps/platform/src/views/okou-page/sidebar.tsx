import { SIDEBAR_INSET_CLASS } from "./sidebar-surface.ts";
import { desktopWorkspaceMode$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { WorkspaceCreateMenu } from "./workspace-create-menu.tsx";
import { ProjectCreateButton } from "../projects/project-row.tsx";
import type { ComponentProps, ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Download,
  Monitor,
  LayoutGrid,
  Package,
  Route,
  PanelLeft,
  PanelLeftClose,
  Plug,
  Search,
} from "lucide-react";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import { Button, ShortcutTooltipGroup, TooltipHint, cn } from "@okouai/ui";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { settingsIcon } from "./components/settings/settings-icon-assets.ts";
import {
  chatRailNavigation$,
  macWorkspaceTitlebar$,
  showChatListToggle$,
  sidebarWithPanel$,
  toggleSidebarOff$,
  handleAccountAction$,
} from "../../signals/okou-page/nav.ts";
import {
  availableMacUpdate$,
  openMacPanel$,
} from "../../signals/desktop-computer.ts";
import { activeRoute$ } from "../../signals/active-route.ts";
import {
  ROUTES,
  type RouteKey,
  type RoutePath,
} from "../../signals/route-paths.ts";
import { assistantName$ } from "../../signals/branding.ts";
import {
  openThreeColumnSearchDialog$,
  setThreeColumnSearchOpen$,
  threeColumnSearchOpen$,
} from "../../signals/okou-page/sidebar-state.ts";
import { OrgSwitcherCompact } from "./org-switcher.tsx";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import { Link } from "../router/link.tsx";
import { showChatThreadInbox$ } from "../../signals/okou-page/chat-thread-filter-selection.ts";
import { AccountDropdown } from "./sidebar-account.tsx";
import { SidebarMcpEntry } from "./connect-mcp-dialog.tsx";
import {
  ChatThreadDialogs,
  ChatThreadsListMenu,
  ChatThreadsSection,
  useChatThreadsFilterLabel,
} from "./sidebar-threads.tsx";
import { threeColumnSidebarChatThreadScrollSignals } from "../../signals/chat-page/sidebar-chat-thread-scroll.ts";

import { ThreeColumnSearchDialog } from "./sidebar-dialogs.tsx";
import { ThreadRecents } from "./thread-recents.tsx";
import { threadRecentsEnabled$ } from "../../signals/external/feature-switch.ts";
import { SidebarUpgradeCard } from "./sidebar-upgrade.tsx";
import { chatListWidth$ } from "../../signals/okou-page/unified-chat-workspace.ts";
import { openThreadFromSearch$ } from "../../signals/chat-page/chat-list-navigation.ts";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";

type NavIcon = (props: { size?: number; className?: string }) => ReactNode;

const slackIcon = settingsIcon("slack");

type ManageNavId = "artifacts" | "computers" | "connectors" | "workflows";
type SidebarNavId = ManageNavId | "chat" | "works";

interface ManageNavItem {
  readonly id: ManageNavId;
  readonly activeKeys: readonly RouteKey[];
  readonly pathname: RoutePath;
  readonly icon: NavIcon;
}

const MANAGE_NAV: readonly ManageNavItem[] = [
  {
    id: "workflows",
    activeKeys: [
      "workflows",
      "workflowDetail",
      "workflowDetailAutomations",
      "workflowDetailVisualization",
      "workflowDetailInstructions",
      "workflowDetailInfo",
    ],
    pathname: "/workflows",
    icon: Route as NavIcon,
  },
  {
    id: "connectors",
    activeKeys: ["connectors"],
    pathname: "/connectors",
    icon: Plug as NavIcon,
  },
  {
    id: "computers",
    activeKeys: ["computers"],
    pathname: ROUTES.computers,
    icon: Monitor as NavIcon,
  },
  {
    id: "artifacts",
    activeKeys: ["artifacts"],
    pathname: "/artifacts",
    icon: Package as NavIcon,
  },
];

interface FooterNavItem {
  readonly id: "works";
  readonly activeKeys: readonly RouteKey[];
  readonly pathname: RoutePath;
  readonly icon: NavIcon;
  readonly iconMark: PublicConnectorCatalogIcon | undefined;
}

const FOOTER_NAV: readonly FooterNavItem[] = [
  {
    id: "works",
    activeKeys: ["works"],
    pathname: "/works",
    icon: LayoutGrid as NavIcon,
    iconMark: slackIcon,
  },
];

// Shared subscription hooks. Each sibling component pulls its own state from
// signals via these instead of receiving anything from a parent through props.

function useManageNavItems() {
  const { t } = useTranslation();

  const manageLabel = (id: ManageNavId): string => {
    switch (id) {
      case "artifacts": {
        return t(($) => {
          return $.appShell.sidebar.navigation.artifacts;
        });
      }
      case "computers": {
        return t(($) => {
          return $.computers.devices;
        });
      }
      case "connectors": {
        return t(($) => {
          return $.appShell.sidebar.navigation.connectors;
        });
      }
      case "workflows": {
        return t(($) => {
          return $.appShell.sidebar.navigation.workflows;
        });
      }
    }
  };
  return MANAGE_NAV.map((item) => {
    return { ...item, label: manageLabel(item.id) };
  });
}

function useFooterNavItems() {
  const { t } = useTranslation();
  const assistantName = useGet(assistantName$);
  return FOOTER_NAV.map((item) => {
    return {
      ...item,
      label: t(
        ($) => {
          return $.appShell.sidebar.navigation.works;
        },
        { assistantName },
      ),
    };
  });
}

// Wraps AccountDropdown with the handler subscription so siblings don't have
// to thread onAccountAction through props.
export function AccountDropdownContainer({
  expanded = false,
}: {
  readonly expanded?: boolean;
}) {
  const onAccountAction = useSet(handleAccountAction$);
  return (
    <AccountDropdown
      onAccountAction={onAccountAction}
      expanded={expanded}
      afterAccount={
        expanded && (
          <>
            <MacUpdateReminder inline />
            <SidebarMcpEntry />
          </>
        )
      }
      showSubscriptionEntry
      showKeyboardShortcuts
    />
  );
}

// --- Three-column (Slack-style) layout ---

// Suppress native link and image drags, keeping intentional thread moves.
const NAV_DRAG_BEHAVIOR =
  "mac-window:[&_:is(a,img):not([draggable=true])]:[-webkit-user-drag:none]";

/* A 36px square in the 72px rail leaves 18px on either side. The Mac window
   also reserves the native controls' width and height above the switcher. */
const RAIL_FRAME =
  "hidden md:flex h-full w-[72px] shrink-0 flex-col items-center py-[18px] mac-window:min-w-[env(titlebar-area-x,0px)] mac-window:pt-[max(18px,env(titlebar-area-height,0px))]";

function RailItemContent({
  caption,
  children,
  isActive = false,
  fullWidth = false,
}: {
  caption: string;
  children: ReactNode;
  isActive?: boolean;
  fullWidth?: boolean;
}) {
  return (
    <>
      <span
        className={`relative inline-flex size-9 items-center justify-center rounded-lg transition-colors duration-200 ${
          isActive
            ? "bg-state-selected text-sidebar-foreground"
            : "text-sidebar-foreground hover:bg-state-hover group-hover:bg-state-hover"
        }`}
      >
        {children}
      </span>
      <span
        className={cn(
          "max-w-full truncate text-[10px] font-medium leading-[14px]",
          !fullWidth && "px-0.5",
          isActive
            ? "text-nav-copy"
            : "text-[color:var(--nav-copy-muted,color-mix(in_oklab,var(--color-sidebar-foreground)_70%,transparent))]",
        )}
      >
        {caption}
      </span>
    </>
  );
}

function MacUpdateReminder({ inline = false }: { readonly inline?: boolean }) {
  const { t } = useTranslation();
  const version = useGet(availableMacUpdate$);
  const openPanel = useSet(openMacPanel$);
  if (!version) {
    return null;
  }

  const label = t(($) => {
    return $.thisMac.update;
  });
  const icon = (
    <>
      <Download />
      <span
        aria-hidden="true"
        className="absolute right-1.5 top-1.5 size-1.5 rounded-full bg-primary"
      />
    </>
  );
  return (
    <TooltipHint
      side={inline ? "top" : "right"}
      delay={200}
      render={
        <Button
          type="button"
          aria-label={label}
          variant="quiet"
          size={inline ? "icon" : "default"}
          iconSize="lg"
          className={
            inline
              ? "shrink-0"
              : "group h-auto w-full shrink-0 flex-col gap-0.5 p-0 hover:bg-transparent active:bg-transparent"
          }
          onClick={() => {
            openPanel("updates");
          }}
        >
          {inline ? (
            icon
          ) : (
            <RailItemContent caption={label}>{icon}</RailItemContent>
          )}
        </Button>
      }
    >
      {t(
        ($) => {
          return $.thisMac.updateAvailable;
        },
        { version },
      )}
    </TooltipHint>
  );
}

function LabeledRailLink({
  id,
  navPath,
  navOptions,
  label,
  icon: Icon,
  iconMark,
  isActive,
  onNavigate,
}: {
  id: SidebarNavId;
  navPath: ComponentProps<typeof Link>["pathname"];
  navOptions?: ComponentProps<typeof Link>["options"];
  label: string;
  icon: NavIcon;
  iconMark?: PublicConnectorCatalogIcon | undefined;
  isActive: boolean;
  onNavigate?: () => void;
}) {
  const { t } = useTranslation();
  const caption =
    id === "workflows"
      ? t(($) => {
          return $.appShell.sidebar.rail.workflows;
        })
      : id === "works"
        ? t(($) => {
            return $.appShell.sidebar.rail.works;
          })
        : label;
  return (
    <Link
      pathname={navPath}
      options={navOptions}
      beforeNavigate={onNavigate}
      aria-label={label}
      aria-current={isActive ? "page" : undefined}
      className="group flex w-full shrink-0 scroll-my-1 flex-col items-center gap-0.5 rounded-lg no-underline outline-hidden focus-visible:ring-2 focus-visible:ring-ring"
    >
      <RailItemContent
        caption={caption}
        isActive={isActive}
        fullWidth={id === "computers"}
      >
        {iconMark ? (
          <ConnectorIcon icon={iconMark} size={16} />
        ) : (
          <Icon size={19} className="shrink-0 opacity-70" />
        )}
      </RailItemContent>
    </Link>
  );
}

export function ThreeColumnChatListToggle({
  hidden,
  drawer = false,
  size = "icon-sm",
  ...props
}: ComponentProps<typeof Button> & {
  hidden: boolean;
  drawer?: boolean;
}) {
  const shortcuts = useGet(shortcuts$);
  const onToggle = useSet(toggleSidebarOff$);
  const unified = useGet(desktopWorkspaceMode$);
  const Icon = unified ? PanelLeft : PanelLeftClose;
  const page = useViewSignal();

  return (
    <Button
      {...props}
      type="button"
      data-workspace-drawer-trigger={drawer ? "" : undefined}
      onClick={() => {
        onToggle(drawer, page);
      }}
      aria-keyshortcuts={shortcuts.toggleChatList.ariaKeyShortcuts}
      variant="quiet"
      size={size}
      iconSize="md"
    >
      <Icon
        size={18}
        className={cn(
          "transition-transform duration-200",
          hidden && !unified && "rotate-180",
        )}
      />
    </Button>
  );
}

/** Sized to the visible glyph of the rail's 19px stroke icons. */
function OkouRailIcon({ className }: { className?: string }) {
  return <OkouLogomark className={cn("size-4", className)} />;
}

function LabeledChatRailLink() {
  const { active, destination } = useGet(chatRailNavigation$);
  const assistantName = useGet(assistantName$);
  const showInbox = useSet(showChatThreadInbox$);
  return (
    <LabeledRailLink
      id="chat"
      navPath={destination.pathname}
      navOptions={destination.options}
      label={assistantName}
      icon={OkouRailIcon}
      isActive={active}
      onNavigate={active ? showInbox : undefined}
    />
  );
}

function LabeledManageRailLinks() {
  const activeId = useGet(activeRoute$);
  const manageNav = useManageNavItems();
  return manageNav.map((item) => {
    return (
      <LabeledRailLink
        key={item.id}
        id={item.id}
        navPath={item.pathname}
        label={item.label}
        icon={item.icon}
        isActive={activeId !== null && item.activeKeys.includes(activeId)}
      />
    );
  });
}

function LabeledFooterRailLinks() {
  const activeId = useGet(activeRoute$);
  const footerNav = useFooterNavItems();
  return footerNav.map((item) => {
    return (
      <LabeledRailLink
        key={item.id}
        id={item.id}
        navPath={item.pathname}
        label={item.label}
        icon={item.icon}
        iconMark={item.iconMark}
        isActive={activeId !== null && item.activeKeys.includes(activeId)}
      />
    );
  });
}

function LabeledNavRail() {
  // Each link group owns its navigation inputs. Workspace/account menus keep
  // their element identity when only a destination or label changes.
  return (
    <LabeledNavRailFrame
      workspaceSwitcher={<OrgSwitcherCompact />}
      accountMenu={<AccountDropdownContainer />}
    />
  );
}

function LabeledNavRailFrame({
  workspaceSwitcher,
  accountMenu,
}: {
  readonly workspaceSwitcher: ReactNode;
  readonly accountMenu: ReactNode;
}) {
  const shortcuts = useGet(shortcuts$);
  const showChatListToggle = useGet(showChatListToggle$);
  const { t } = useTranslation();
  return (
    <aside
      data-slot="nav-rail"
      data-testid="labeled-nav-rail"
      // The rail is part of the page ground the sheet floats on, so it takes
      // no fill or edge of its own.
      className={cn(RAIL_FRAME, NAV_DRAG_BEHAVIOR)}
    >
      <div className="mb-3 shrink-0">{workspaceSwitcher}</div>
      {showChatListToggle && (
        <div className="mb-3 shrink-0">
          <ShortcutTooltipGroup
            side="right"
            items={[
              {
                shortcut: shortcuts.toggleChatList.binding,
                // Match the rail's 36px nav chips, not the header's 32px.
                trigger: (
                  <ThreeColumnChatListToggle
                    hidden
                    size="icon"
                    aria-label={t(($) => {
                      return $.appShell.sidebar.showChatList;
                    })}
                  />
                ),
              },
            ]}
          />
        </div>
      )}
      {/* Keep focus-ring clearance inside the scrollport. The top margin
          preserves the first item's position while adding room for its ring. */}
      <nav
        aria-label={t(($) => {
          return $.appShell.sidebar.ariaLabel;
        })}
        className="-mt-1 flex min-h-0 w-full flex-1 flex-col items-center gap-3 overflow-y-auto px-1.5 pb-2 pt-1"
      >
        <LabeledChatRailLink />
        <LabeledManageRailLinks />
        <LabeledFooterRailLinks />
      </nav>
      <div className="flex w-full shrink-0 flex-col items-center gap-2 px-1.5 pt-1">
        <MacUpdateReminder />
        {accountMenu}
      </div>
    </aside>
  );
}

export function ThreeColumnSearchDialogContainer() {
  const open = useGet(threeColumnSearchOpen$);
  const onOpenChange = useSet(setThreeColumnSearchOpen$);
  const selectThread = useSet(openThreadFromSearch$);

  if (!open) {
    return null;
  }

  return (
    <ThreeColumnSearchDialog
      onOpenChange={onOpenChange}
      onSelectChatThread={selectThread}
    />
  );
}

function ChatListHeader() {
  const shortcuts = useGet(shortcuts$);
  const openThreeColumnSearch = useSet(openThreeColumnSearchDialog$);
  const { t } = useTranslation();
  // My Okou has a single chat list, so the header carries the list's actions
  // instead of a title, and New chat leads the list itself. An active filter
  // still names itself beside the toggle so a filtered list never looks like
  // the inbox.
  const filterLabel = useChatThreadsFilterLabel();
  const searchLabel = t(($) => {
    return $.appShell.sidebar.searchWorkspace;
  });
  const searchItem = {
    shortcut: shortcuts.searchWorkspace.binding,
    trigger: (
      <Button
        type="button"
        onClick={() => {
          openThreeColumnSearch();
        }}
        aria-label={searchLabel}
        aria-keyshortcuts={shortcuts.searchWorkspace.ariaKeyShortcuts}
        variant="quiet"
        size="icon-sm"
        iconSize="md"
      >
        <Search />
      </Button>
    ),
  };
  const toggleItem = {
    shortcut: shortcuts.toggleChatList.binding,
    trigger: (
      <ThreeColumnChatListToggle
        hidden={false}
        aria-label={t(($) => {
          return $.appShell.sidebar.hideChatList;
        })}
      />
    ),
  };
  return (
    <div
      className={cn(
        "flex shrink-0 items-center gap-1 pb-2 pt-3 mac-window:[app-region:drag] mac-control:[app-region:no-drag]",
        SIDEBAR_INSET_CLASS,
      )}
    >
      <>
        <ShortcutTooltipGroup items={[toggleItem]} />
        <span className="min-w-0 flex-1 truncate pl-1 text-[15px] font-semibold text-nav-copy">
          {filterLabel}
        </span>
        <ShortcutTooltipGroup items={[searchItem]} />
        <ProjectCreateButton />
        <ChatThreadsListMenu />
      </>
    </div>
  );
}

export function ChatListColumn() {
  const width = useGet(chatListWidth$);
  return (
    <aside
      data-testid="chat-list-column"
      className={cn(
        "hidden md:flex shrink-0 flex-col",
        NAV_DRAG_BEHAVIOR,
        // The list is the leading part of the workspace sheet, which owns the
        // frame. It sits half a step toward the ground, so it reads below the
        // content without leaving the sheet.
        "relative rounded-l-2xl bg-workspace-canvas-recessed",
      )}
      style={{ width }}
    >
      <ChatListHeader />
      <SidebarChats />
      {/* Collapses to nothing when SidebarUpgradeCard renders null, so the
          thread list reaches the column bottom instead of clipping its last
          row above a reserved strip. */}
      <div className={cn("pb-3 empty:hidden", SIDEBAR_INSET_CLASS)}>
        <SidebarUpgradeCard />
      </div>
    </aside>
  );
}

export function SidebarChats() {
  const showRecents = useGet(threadRecentsEnabled$);
  return (
    <>
      <div className="flex min-h-0 flex-1 flex-col overflow-hidden pt-1">
        <ChatThreadsSection
          scrollSignals={threeColumnSidebarChatThreadScrollSignals}
          contentClassName={SIDEBAR_INSET_CLASS}
        />
      </div>
      {showRecents && <ThreadRecents />}
    </>
  );
}

export function SidebarReveal() {
  const { t } = useTranslation();
  const unified = useGet(desktopWorkspaceMode$);
  const titlebar = useGet(macWorkspaceTitlebar$);
  const hidden = useGet(showChatListToggle$) && !titlebar;
  const split = useGet(sidebarWithPanel$);
  if (!unified || (!hidden && !split)) {
    return null;
  }
  const label = t(($) => {
    return $.appShell.sidebar.workspace.open;
  });
  return (
    <div
      data-sidebar-reveal=""
      className={cn(
        "mr-2 flex shrink-0 items-center gap-1",
        !hidden && "workspace-wide:hidden",
        // Keep the create menu and title in place beside the pinned toggle.
        split ? "workspace-wide:pl-9" : "pl-9",
      )}
    >
      {split && (
        <ThreeColumnChatListToggle
          hidden
          drawer
          className="workspace-wide:hidden"
          showTooltip
          aria-label={label}
        />
      )}
      <WorkspaceCreateMenu />
    </div>
  );
}

/** The nav rail and the dialogs it opens; the chat list lives in the sheet. */
export function Sidebar() {
  const unified = useGet(desktopWorkspaceMode$);
  return (
    <>
      {!unified && <LabeledNavRail />}
      <ThreeColumnSearchDialogContainer />

      <ChatThreadDialogs />
    </>
  );
}
