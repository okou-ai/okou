import { command, computed, state } from "ccstate";
import { activeRoute$ } from "../active-route.ts";
import { pageLayout$ } from "../react-router.ts";
import {
  detachedNavigateTo$,
  panelRouteParams$,
  pathParams$,
  sidebarSearchParams$,
  replaceSidebarParams$,
} from "../route.ts";
import { ROUTES, type RouteKey } from "../route-paths.ts";

import { panelCollapsed$, panelSession$ } from "../chat-page/panel-location.ts";
import { desktopWorkspaceMode$ } from "./workspace-sidebar-mode.ts";
import { mobileChatViewport$ } from "./pwa-navigation.ts";
import {
  setStoredChatListHidden$,
  storedChatListHidden$,
} from "./unified-chat-workspace.ts";

export const navigateToChat$ = command(({ set }, chatThreadId: string) => {
  set(detachedNavigateTo$, "/chats/:threadId", {
    pathParams: { threadId: chatThreadId },
  });
});

// With mobile navigation the bare chat page URL is the chat list, so a new
// chat asks for the composer explicitly.
export const navigateToNewChat$ = command(
  ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(
      detachedNavigateTo$,
      ROUTES.home,
      get(mobileChatViewport$)
        ? { searchParams: new URLSearchParams({ compose: "1" }) }
        : undefined,
    );
  },
);

export const desktopChatList$ = computed((get) => {
  const layout = get(pageLayout$);
  return (
    !get(mobileChatViewport$) &&
    (layout === "chat" || (layout === "sidebar" && get(desktopWorkspaceMode$)))
  );
});

// The hosted app ships separately. Only a Mac helper that can move the
// native buttons may give the workspace sheet the top of the window.
export const macWorkspaceTitlebar$ = computed((get) => {
  const desktop = window.okouDesktop;
  if (
    !desktop?.setWorkspaceTitlebar ||
    !get(desktopChatList$) ||
    !get(desktopWorkspaceMode$)
  ) {
    return false;
  }
  // Older helpers accept only a boolean and position the buttons for an inset sheet.
  return desktop.workspaceTitlebarMode ?? true;
});

export const sidebarWithPanel$ = computed((get) => {
  return (
    get(desktopWorkspaceMode$) && !!get(panelSession$) && !get(panelCollapsed$)
  );
});

export const sidebarDrawerOpen$ = computed((get) => {
  return (
    get(sidebarWithPanel$) && get(sidebarSearchParams$).get("sb_open") === "1"
  );
});

export const setSidebarDrawerOpen$ = command(({ get, set }, open: boolean) => {
  const current = get(sidebarSearchParams$);
  if (open === (current.get("sb_open") === "1")) {
    return;
  }
  const params = new URLSearchParams(current);
  if (open) {
    params.set("sb_open", "1");
  } else {
    params.delete("sb_open");
  }
  set(replaceSidebarParams$, params);
});

// Keyboard and desktop menu actions follow the button CSS exposes.
export function hasDrawerTrigger(): boolean {
  return (
    document
      .querySelector("[data-workspace-drawer-trigger]")
      ?.checkVisibility() ?? false
  );
}

export const showChatListToggle$ = computed((get) => {
  return get(desktopChatList$) && get(storedChatListHidden$);
});

export const toggleSidebarOff$ = command(
  ({ get, set }, drawer: boolean, signal: AbortSignal) => {
    if (drawer || get(sidebarDrawerOpen$)) {
      set(setSidebarDrawerOpen$, !get(sidebarDrawerOpen$));
      return;
    }
    set(setStoredChatListHidden$, !get(storedChatListHidden$), signal);
  },
);

export function shouldHandleShortcutPress(event: KeyboardEvent): boolean {
  return !event.repeat && !event.isComposing && event.keyCode !== 229;
}

export const showChatSidebar$ = command(({ get, set }, signal: AbortSignal) => {
  if (get(sidebarWithPanel$) && hasDrawerTrigger()) {
    set(setSidebarDrawerOpen$, true);
  } else {
    set(setStoredChatListHidden$, false, signal);
  }
});

export function isChatRoute(key: RouteKey | null): boolean {
  return (
    key === "home" || key === "forYou" || key === "chat" || key === "project"
  );
}

// New chat replaces only the main page in the workspace sidebar layout.
export const workspaceNewChatOptions$ = computed((get) => {
  if (!get(desktopWorkspaceMode$)) {
    return undefined;
  }
  // Keep the chosen directory and filters, but reveal the composer behind the drawer.
  const searchParams = new URLSearchParams(get(sidebarSearchParams$));
  searchParams.delete("sb_open");
  return { panel: get(panelRouteParams$), searchParams };
});

// Only the original rail returns to a remembered page.
type ChatRailDestination =
  | {
      readonly pathname: typeof ROUTES.home | typeof ROUTES.forYou;
      readonly options?: never;
    }
  | {
      readonly pathname: typeof ROUTES.chat;
      readonly options: {
        readonly pathParams: { readonly threadId: string };
      };
    }
  | {
      readonly pathname: typeof ROUTES.project;
      readonly options: {
        readonly pathParams: { readonly projectId: string };
      };
    };

const internalLastVisitedChatPage$ = state<ChatRailDestination>({
  pathname: ROUTES.home,
});

export const recordLastVisitedChatPage$ = command(({ get, set }) => {
  if (get(desktopWorkspaceMode$)) {
    return;
  }
  const route = get(activeRoute$);
  if (route === "home") {
    set(internalLastVisitedChatPage$, {
      pathname: ROUTES.home,
    });
    return;
  }
  if (route === "forYou") {
    set(internalLastVisitedChatPage$, {
      pathname: ROUTES.forYou,
    });
    return;
  }
  if (route === "project") {
    const projectId = get(pathParams$)?.projectId;
    if (typeof projectId === "string" && projectId.length > 0) {
      set(internalLastVisitedChatPage$, {
        pathname: ROUTES.project,
        options: {
          pathParams: { projectId },
        },
      });
    }
    return;
  }
  if (route === "chat") {
    const threadId = get(pathParams$)?.threadId;
    if (typeof threadId === "string" && threadId.length > 0) {
      set(internalLastVisitedChatPage$, {
        pathname: ROUTES.chat,
        options: {
          pathParams: { threadId },
        },
      });
    }
  }
});

export const chatRailNavigation$ = computed((get) => {
  const active = isChatRoute(get(activeRoute$));
  const destination: ChatRailDestination = active
    ? { pathname: ROUTES.home }
    : get(internalLastVisitedChatPage$);
  return { active, destination };
});

export type AccountAction = "lab" | "signout";

export const handleAccountAction$ = command(
  ({ set }, action: AccountAction) => {
    if (action === "lab") {
      set(detachedNavigateTo$, ROUTES.lab);
    }
  },
);
