import { command } from "ccstate";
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
import { isStandaloneMode } from "./settings/connectors.ts";
import { showChatThreadInbox$ } from "./chat-thread-filter-selection.ts";
import { mobileChatViewport$ } from "./pwa-navigation.ts";
import {
  chatRailNavigation$,
  desktopChatList$,
  navigateToNewChat$,
  shouldHandleShortcutPress,
  toggleSidebarOff$,
} from "./nav.ts";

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
          shouldHandle: shouldHandleShortcutPress,
          run: () => {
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
