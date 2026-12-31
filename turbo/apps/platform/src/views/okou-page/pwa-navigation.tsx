import { useGet, useLastResolved } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  ArrowLeft,
  MessageCircle,
  Monitor,
  Package,
  Plug,
  User,
} from "lucide-react";
import { EmbeddedGuide } from "./embedded-guide.tsx";
import { cn } from "@okouai/ui";
import { sidebarSection$, sidebarSearchParams$ } from "../../signals/route.ts";
import {
  sectionParams,
  type SidebarSection,
} from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { workspaceModeEnabled$ } from "../../signals/external/feature-switch.ts";
import { homeDirectory$ } from "../../signals/okou-page/pwa-navigation.ts";
import { activeRoute$ } from "../../signals/active-route.ts";
import { isChatRoute } from "../../signals/okou-page/nav.ts";
import { pwaHasUnreadChats$ } from "../../signals/okou-page/pwa-chat-list.ts";
import {
  isWorkflowDetailRouteKey,
  ROUTES,
  type RouteKey,
} from "../../signals/route-paths.ts";
import { Link } from "../router/link.tsx";
import { UnreadIndicator } from "./unread-indicator.tsx";

type PwaParentPathname = typeof ROUTES.me | typeof ROUTES.workflows;

function PwaBackLink({
  pathname,
  label,
}: {
  readonly pathname: Parameters<typeof Link>[0]["pathname"];
  readonly label: string;
}) {
  const unified = useGet(workspaceModeEnabled$);
  const sidebar = useGet(sidebarSearchParams$);
  const section = useGet(sidebarSection$);
  const workflows =
    unified && pathname === ROUTES.workflows && section === "workflows";
  return (
    <Link
      pathname={workflows ? ROUTES.home : pathname}
      options={{
        panel: new URLSearchParams(),
        sidebar: workflows ? sidebar : new URLSearchParams(),
      }}
      aria-label={label}
      className="flex size-11 shrink-0 items-center justify-center rounded-lg text-foreground transition-colors hover:bg-state-hover"
    >
      <ArrowLeft className="size-5" />
    </Link>
  );
}

export function PwaBackToChats() {
  const { t } = useTranslation();

  return (
    <PwaBackLink
      pathname={ROUTES.home}
      label={t(($) => {
        return $.appShell.pwaNavigation.backToChats;
      })}
    />
  );
}

// Workflows and Works are opened from Me, so each page steps back one
// level toward it. Tab roots have no parent.
function pwaParentPathname(route: RouteKey | null): PwaParentPathname | null {
  if (route === "workflows" || route === "works") {
    return ROUTES.me;
  }
  if (isWorkflowDetailRouteKey(route)) {
    return ROUTES.workflows;
  }
  return null;
}

export function PwaBackToParent() {
  const { t } = useTranslation();
  const route = useGet(activeRoute$);
  const section = useGet(sidebarSection$);
  const pathname =
    route === "home" && section === "workflows"
      ? ROUTES.me
      : pwaParentPathname(route);
  if (!pathname) {
    return null;
  }
  return (
    <PwaBackLink
      pathname={pathname}
      label={t(($) => {
        return $.appShell.pwaNavigation.back;
      })}
    />
  );
}

function PwaTabUnreadIndicator() {
  const hasUnreadChats = useLastResolved(pwaHasUnreadChats$);
  if (!hasUnreadChats) {
    return null;
  }
  // The background ring cuts the dot out of the icon stroke it overlaps.
  return (
    <span className="absolute -right-1 -top-1 flex rounded-full bg-background p-0.5">
      <UnreadIndicator />
    </span>
  );
}

function useActiveTab(): SidebarSection | "me" {
  const route = useGet(activeRoute$);
  const section = useGet(sidebarSection$);
  const directory = useGet(homeDirectory$);
  if (route === "home" && directory) {
    return section === "workflows" ? "me" : section;
  }
  if (route === "computers") {
    return "devices";
  }
  if (route === "connectors" || route === "artifacts") {
    return route;
  }
  return isChatRoute(route) ? "chats" : "me";
}

export function usePwaLabels() {
  const { t } = useTranslation();
  return {
    agents: t(($) => {
      return $.localAgent.title;
    }),
    workflows: t(($) => {
      return $.appShell.sidebar.navigation.workflows;
    }),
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
    navigation: t(($) => {
      return $.appShell.pwaNavigation.navigation;
    }),
    me: t(($) => {
      return $.appShell.pwaNavigation.me;
    }),
  };
}

const tabs = {
  chats: {
    pathname: ROUTES.home,
    Icon: MessageCircle,
    filledPath: "M22 12a10 10 0 0 1-14.3 9L2 22l1-5.7A10 10 0 1 1 22 12Z",
  },
  connectors: {
    pathname: ROUTES.connectors,
    Icon: Plug,
    filledPath:
      "M7 2h2v6h6V2h2v6h2v5a7 7 0 0 1-6 6.93V23h-2v-3.07A7 7 0 0 1 5 13V8h2V2Z",
  },
  devices: {
    pathname: ROUTES.computers,
    Icon: Monitor,
    filledPath: "M2 3h20v15h-9v2h4v2H7v-2h4v-2H2Z",
  },
  artifacts: {
    pathname: ROUTES.artifacts,
    Icon: Package,
    filledPath:
      "m12 2 10 5.5v9L12 22 2 16.5v-9L12 2Zm0 10.2L3.5 7.5l-.7 1.3 8.45 4.65v6.8h1.5v-6.8l8.45-4.65-.7-1.3-8.5 4.7Zm4.14-3.98-8-4.4-.72 1.31 8 4.4.72-1.31Z",
  },
  me: {
    pathname: ROUTES.me,
    Icon: User,
    filledPath:
      "M17 7A5 5 0 1 1 7 7a5 5 0 0 1 10 0ZM10 14h4a7 7 0 0 1 7 7v1H3v-1a7 7 0 0 1 7-7Z",
  },
} as const;

export function PwaBottomNavigation() {
  const unified = useGet(workspaceModeEnabled$);
  const current = useActiveTab();
  const labels = usePwaLabels();
  const keys = unified
    ? (["chats", "devices", "connectors", "artifacts", "me"] as const)
    : (["chats", "connectors", "devices", "artifacts", "me"] as const);
  return (
    <nav
      aria-label={labels.navigation}
      className="grid grid-flow-col auto-cols-fr shrink-0 gap-1 border-t border-border/50 bg-background px-2 pt-1 pb-safe [view-transition-name:pwa-tab-bar] [[data-keyboard-open=true]_&]:hidden"
    >
      {keys.map((key) => {
        const { pathname, Icon, filledPath } = tabs[key];
        const active = current === key;
        const directory = unified && key !== "me";
        return (
          <Link
            key={key}
            pathname={directory ? ROUTES.home : pathname}
            options={
              unified
                ? {
                    sidebar:
                      key === "me" ? new URLSearchParams() : sectionParams(key),
                    panel: new URLSearchParams(),
                  }
                : undefined
            }
            aria-current={active ? "page" : undefined}
            className={cn(
              "flex min-h-14 min-w-0 flex-col items-center justify-center gap-1 rounded-lg font-medium transition-colors",
              unified || pathname === ROUTES.computers
                ? "text-[clamp(10px,3vw,12px)] tracking-tight"
                : "px-1 text-xs",
              active
                ? "text-brand-text hover:text-brand-text-hover"
                : "text-muted-foreground hover:text-foreground",
            )}
          >
            <span className="relative flex">
              {active ? (
                <svg
                  viewBox="0 0 24 24"
                  className="size-5 fill-current"
                  aria-hidden="true"
                >
                  <path d={filledPath} fillRule="evenodd" />
                </svg>
              ) : (
                <Icon className="size-5" aria-hidden="true" />
              )}
              {key === "chats" && <PwaTabUnreadIndicator />}
            </span>
            <span className="max-w-full truncate">{labels[key]}</span>
          </Link>
        );
      })}
      <EmbeddedGuide />
    </nav>
  );
}
