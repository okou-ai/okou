import { command, computed, state } from "ccstate";
import { activeRoute$ } from "../active-route.ts";
import { pageLayout$ } from "../react-router.ts";
import { detachedNavigateTo$, pathParams$, searchParams$ } from "../route.ts";
import { ROUTES, type RouteKey } from "../route-paths.ts";
import { SIDEBAR_PARAM } from "../chat-page/chat-thread-pane-navigation.ts";
import { setupGlobalShortcut } from "../../lib/setup-global-shortcut.ts";
import { GLOBAL_KEYBOARD_SHORTCUTS } from "../../lib/global-keyboard-shortcuts.ts";
import { setChatShortcutHelpOpen$ } from "../chat-page/chat-shortcut-help.ts";
import { openThreeColumnSearchDialog$ } from "./sidebar-state.ts";
import { writeToClipboard } from "./clipboard.ts";
import { isStandaloneMode } from "./settings/connectors.ts";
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

export const setupGlobalKeyboardShortcuts$ = command(
  ({ get, set }, signal: AbortSignal) => {
    return setupGlobalShortcut(
      {
        [GLOBAL_KEYBOARD_SHORTCUTS.toggleChatList.binding]: {
          allowInEditableTarget: true,
          shouldHandle: () => {
            return get(desktopChatList$);
          },
          run: () => {
            set(toggleSidebarOff$);
          },
        },
        "mod+l": {
          allowInEditableTarget: true,
          shouldHandle: () => {
            return isStandaloneMode();
          },
          run: async () => {
            await writeToClipboard(window.location.href);
          },
        },
        [GLOBAL_KEYBOARD_SHORTCUTS.newChat.binding]: {
          allowInEditableTarget: true,
          run: async () => {
            await set(navigateToNewChat$, signal);
          },
        },
        [GLOBAL_KEYBOARD_SHORTCUTS.searchWorkspace.binding]: {
          allowInEditableTarget: true,
          shouldHandle: shouldHandleShortcutPress,
          run: () => {
            set(openThreeColumnSearchDialog$);
          },
        },
        [GLOBAL_KEYBOARD_SHORTCUTS.showShortcuts.binding]: {
          run: () => {
            set(setChatShortcutHelpOpen$, true);
          },
        },
      },
      signal,
    );
  },
);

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
      readonly options?: undefined;
    }
  | {
      readonly pathname: typeof ROUTES.chat;
      readonly options: {
        readonly pathParams: { readonly threadId: string };
        readonly searchParams?: URLSearchParams;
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
  const route = get(activeRoute$);
  if (route === "home") {
    set(internalLastVisitedChatPage$, { pathname: ROUTES.home });
    return;
  }
  if (route === "forYou") {
    set(internalLastVisitedChatPage$, { pathname: ROUTES.forYou });
    return;
  }
  if (route === "project") {
    const projectId = get(pathParams$)?.projectId;
    if (typeof projectId === "string" && projectId.length > 0) {
      set(internalLastVisitedChatPage$, {
        pathname: ROUTES.project,
        options: { pathParams: { projectId } },
      });
    }
    return;
  }
  if (route === "chat") {
    const threadId = get(pathParams$)?.threadId;
    if (typeof threadId === "string" && threadId.length > 0) {
      const sidebarThreadId = get(searchParams$).get(SIDEBAR_PARAM);
      const searchParams =
        sidebarThreadId && sidebarThreadId !== threadId
          ? new URLSearchParams({ [SIDEBAR_PARAM]: sidebarThreadId })
          : undefined;
      set(internalLastVisitedChatPage$, {
        pathname: ROUTES.chat,
        options: {
          pathParams: { threadId },
          ...(searchParams ? { searchParams } : {}),
        },
      });
    }
  }
});

export const chatRailDestination$ = computed((get): ChatRailDestination => {
  if (isChatRoute(get(activeRoute$))) {
    return { pathname: ROUTES.home };
  }
  return get(internalLastVisitedChatPage$);
});

export type AccountAction = "lab" | "signout";

export const handleAccountAction$ = command(
  ({ set }, action: AccountAction) => {
    if (action === "lab") {
      set(detachedNavigateTo$, ROUTES.lab);
    }
  },
);
