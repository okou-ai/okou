import { command, computed, state } from "ccstate";
import { keepPanelOnNavigation$ } from "../external/feature-switch.ts";
import { activeRoute$ } from "../active-route.ts";
import { sideChatId } from "../chat-page/panel-location.ts";
import { pageLayout$ } from "../react-router.ts";
import {
  detachedNavigateTo$,
  pathParams$,
  panelRouteParams$,
} from "../route.ts";
import { ROUTES, type RouteKey } from "../route-paths.ts";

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
  return get(pageLayout$) === "chat" && !get(mobileChatViewport$);
});

export const showChatListToggle$ = computed((get) => {
  return get(desktopChatList$) && get(storedChatListHidden$);
});

export const toggleSidebarOff$ = command(({ get, set }) => {
  set(setStoredChatListHidden$, !get(storedChatListHidden$));
});

export function shouldHandleShortcutPress(event: KeyboardEvent): boolean {
  return !event.repeat && !event.isComposing && event.keyCode !== 229;
}

export const showChatSidebar$ = command(({ set }) => {
  set(setStoredChatListHidden$, false);
});

export function isChatRoute(key: RouteKey | null): boolean {
  return (
    key === "home" || key === "forYou" || key === "chat" || key === "project"
  );
}

type ChatRailDestination =
  | {
      readonly pathname: typeof ROUTES.home | typeof ROUTES.forYou;
      readonly options?: { readonly panel: URLSearchParams };
    }
  | {
      readonly pathname: typeof ROUTES.chat;
      readonly options: {
        readonly pathParams: { readonly threadId: string };
        readonly panel: URLSearchParams;
      };
    }
  | {
      readonly pathname: typeof ROUTES.project;
      readonly options: {
        readonly pathParams: { readonly projectId: string };
        readonly panel: URLSearchParams;
      };
    };

const internalLastVisitedChatPage$ = state<ChatRailDestination>({
  pathname: ROUTES.home,
});

export const recordLastVisitedChatPage$ = command(({ get, set }) => {
  const route = get(activeRoute$);
  if (route === "home") {
    set(internalLastVisitedChatPage$, {
      pathname: ROUTES.home,
      options: { panel: get(panelRouteParams$) },
    });
    return;
  }
  if (route === "forYou") {
    set(internalLastVisitedChatPage$, {
      pathname: ROUTES.forYou,
      options: { panel: get(panelRouteParams$) },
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
          panel: get(panelRouteParams$),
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
          panel: get(panelRouteParams$),
        },
      });
    }
  }
});

function withoutRailPanel<T extends ChatRailDestination>(destination: T) {
  return {
    ...destination,
    options: { ...destination.options, panel: new URLSearchParams() },
  };
}

// A sidebar delete can finish after leaving chat. The rail and keyboard
// shortcut share this return destination even when no chat is on screen.
export const forgetDeletedChat$ = command(({ get, set }, threadId: string) => {
  const last = get(internalLastVisitedChatPage$);
  const page =
    last.options && sideChatId(last.options.panel) === threadId
      ? withoutRailPanel(last)
      : last;
  if (
    page.pathname === ROUTES.chat &&
    page.options.pathParams.threadId === threadId
  ) {
    set(internalLastVisitedChatPage$, {
      pathname: ROUTES.home,
      options: { panel: page.options.panel },
    });
  } else if (page !== last) {
    set(internalLastVisitedChatPage$, page);
  }
});

export const chatRailNavigation$ = computed((get) => {
  const active = isChatRoute(get(activeRoute$));
  const destination: ChatRailDestination = active
    ? { pathname: ROUTES.home, options: { panel: new URLSearchParams() } }
    : get(internalLastVisitedChatPage$);
  if (!active && !get(keepPanelOnNavigation$)) {
    return { active, destination: withoutRailPanel(destination) };
  }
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
