import { command, computed } from "ccstate";
import type { DesktopMenuCommand } from "../../lib/desktop-menu.ts";
import { onDomEventFn } from "../utils.ts";
import { storedChatListHidden$ } from "./unified-chat-workspace.ts";
import { detachedNavigateTo$ } from "../route.ts";
import { setupGlobalShortcut } from "../../lib/setup-global-shortcut.ts";
import { GLOBAL_KEYBOARD_SHORTCUTS } from "../../lib/global-keyboard-shortcuts.ts";
import {
  canToggleWorkspacePanel$,
  toggleWorkspacePanel$,
} from "../chat-page/workspace-panel-shortcut.ts";
import { setChatShortcutHelpOpen$ } from "../chat-page/chat-shortcut-help.ts";
import { openThreeColumnSearchDialog$ } from "./sidebar-state.ts";
import { writeToClipboard } from "./clipboard.ts";
import { showChatThreadInbox$ } from "./chat-thread-filter-selection.ts";
import { mobileChatViewport$ } from "./pwa-navigation.ts";
import {
  chatRailNavigation$,
  desktopChatList$,
  navigateToNewChat$,
  shouldHandleShortcutPress,
  toggleSidebarOff$,
} from "./nav.ts";

export const desktopMenuChatList$ = computed((get) => {
  if (!get(desktopChatList$)) {
    return null;
  }
  return get(storedChatListHidden$) ? "hidden" : "shown";
});

export const setupChatListShortcut$ = command(
  ({ get, set }, signal: AbortSignal) => {
    setupGlobalShortcut(
      {
        [GLOBAL_KEYBOARD_SHORTCUTS.toggleChatList.binding]: {
          allowInEditableTarget: true,
          shouldHandle: () => {
            return get(desktopChatList$);
          },
          run: () => {
            set(toggleSidebarOff$, signal);
          },
        },
      },
      signal,
    );
  },
);

export const setupGlobalKeyboardShortcuts$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const actions = {
      newChat: () => {
        if (get(mobileChatViewport$)) {
          set(navigateToNewChat$, signal);
          return;
        }
        const { active, destination } = get(chatRailNavigation$);
        if (active) {
          set(showChatThreadInbox$);
        }
        set(detachedNavigateTo$, destination.pathname, destination.options);
      },
      copyLink: async () => {
        await writeToClipboard(window.location.href);
      },
      searchWorkspace: () => {
        set(openThreeColumnSearchDialog$);
      },
      showShortcuts: () => {
        set(setChatShortcutHelpOpen$, true);
      },
      toggleChatList: () => {
        if (get(desktopChatList$)) {
          set(toggleSidebarOff$, signal);
        }
      },
    };
    const unsubscribe = window.okouDesktop?.applicationMenu?.subscribe(
      onDomEventFn((action: DesktopMenuCommand) => {
        if (
          !signal.aborted &&
          !document.querySelector('[role="dialog"]') &&
          !document.activeElement?.closest("[data-browser-session-cdp-viewer]")
        ) {
          return actions[action]();
        }
      }),
    );
    if (unsubscribe) {
      signal.addEventListener("abort", unsubscribe, { once: true });
    }
    setupGlobalShortcut(
      {
        [GLOBAL_KEYBOARD_SHORTCUTS.toggleWorkspacePanel.binding]: {
          allowInEditableTarget: true,
          shouldHandle: (event) => {
            return (
              shouldHandleShortcutPress(event) && get(canToggleWorkspacePanel$)
            );
          },
          run: () => {
            return set(toggleWorkspacePanel$, signal);
          },
        },
        [GLOBAL_KEYBOARD_SHORTCUTS.copyLink.binding]: {
          allowInEditableTarget: true,
          shouldHandle: GLOBAL_KEYBOARD_SHORTCUTS.copyLink.isEnabled,
          run: actions.copyLink,
        },
        [GLOBAL_KEYBOARD_SHORTCUTS.newChat.binding]: {
          allowInEditableTarget: true,
          shouldHandle: shouldHandleShortcutPress,
          run: actions.newChat,
        },
        [GLOBAL_KEYBOARD_SHORTCUTS.searchWorkspace.binding]: {
          allowInEditableTarget: true,
          shouldHandle: shouldHandleShortcutPress,
          run: actions.searchWorkspace,
        },
        [GLOBAL_KEYBOARD_SHORTCUTS.showShortcuts.binding]: {
          run: actions.showShortcuts,
        },
      },
      signal,
    );
  },
);
