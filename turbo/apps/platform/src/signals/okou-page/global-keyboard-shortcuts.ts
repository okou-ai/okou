import { command, computed } from "ccstate";
import type { DesktopMenuCommand } from "../../lib/desktop-menu.ts";
import { sidebarSectionShortcuts } from "../../lib/global-keyboard-shortcuts.ts";
import { hasOpenDialog } from "../../lib/has-open-dialog.ts";
import {
  type SidebarNavigationDirection,
  sidebarSections,
  desktopWorkspaceMode$,
} from "./workspace-sidebar-mode.ts";
import {
  sidebarSection$,
  navigateSidebar$,
  detachedNavigateTo$,
} from "../route.ts";
import { onDomEventFn, waitForBrowserPaint } from "../utils.ts";
import { chatListBindings$ } from "../chat-page/chat-list-bindings.ts";
import {
  selectAdjacentArtifact$,
  selectAdjacentDevice$,
} from "./workspace-directory.ts";
import { ROUTES } from "../route-paths.ts";
import { openProjectEditor$ } from "../projects/project-ui.ts";
import { storedChatListHidden$ } from "./unified-chat-workspace.ts";
import {
  type NumberedShortcutBinding,
  setupGlobalShortcut,
} from "../../lib/setup-global-shortcut.ts";
import { shortcuts$ } from "./settings/user-preferences.ts";
import { rootRecordingEnabled$ } from "../external/feature-switch.ts";
import { toggleRootVoiceShortcut$ } from "./root-voice-navigation.ts";
import {
  canToggleWorkspacePanel$,
  canToggleWorkspacePanelFullscreen$,
  hasPanelFullscreenControl,
  toggleWorkspacePanel$,
  toggleWorkspacePanelFullscreen$,
} from "../chat-page/workspace-panel-shortcut.ts";
import {
  canCloseActivePanelTab$,
  closeActivePanelTab$,
  switchPanelTab$,
} from "../chat-page/panel-tabs.ts";
import {
  canUseMainTabs$,
  closeMainTab$,
  switchMainTab$,
} from "../chat-page/main-tabs.ts";
import { setChatShortcutHelpOpen$ } from "../chat-page/chat-shortcut-help.ts";
import { openThreeColumnSearchDialog$ } from "./sidebar-state.ts";
import { showChatThreadInbox$ } from "./chat-thread-filter-selection.ts";
import { mobileChatViewport$ } from "./pwa-navigation.ts";
import {
  hasDrawerTrigger,
  sidebarNavigationTarget$,
  sidebarDrawerOpen$,
  showChatSidebar$,
  chatRailNavigation$,
  desktopChatList$,
  navigateToNewChat$,
  workspaceNewChatOptions$,
  shouldHandleShortcutPress,
  toggleSidebarOff$,
} from "./nav.ts";

export const desktopMenuChatList$ = computed((get) => {
  if (!get(desktopChatList$)) {
    return null;
  }
  return get(storedChatListHidden$) ? "hidden" : "shown";
});

// Remote desktop and terminal sessions own their keyboard input.
function sessionOwnsKeyboard(event: KeyboardEvent) {
  return (
    event.target instanceof HTMLCanvasElement ||
    event.target instanceof HTMLTextAreaElement
  );
}

const moveSidebarSelection$ = command(
  async (
    { get, set },
    direction: SidebarNavigationDirection,
    signal: AbortSignal,
  ) => {
    const section = get(sidebarNavigationTarget$);
    if (!section) {
      return;
    }
    if (
      get(desktopWorkspaceMode$) &&
      get(storedChatListHidden$) &&
      !get(sidebarDrawerOpen$)
    ) {
      set(showChatSidebar$, signal);
      await waitForBrowserPaint(signal);
      signal.throwIfAborted();
      if (get(sidebarNavigationTarget$) !== section) {
        return;
      }
    }
    switch (section) {
      case "chats": {
        return set(get(chatListBindings$).navigate$, direction, signal);
      }
      case "devices": {
        return set(selectAdjacentDevice$, direction);
      }
      case "artifacts": {
        return set(selectAdjacentArtifact$, direction);
      }
    }
  },
);

const searchSidebar$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (get(sidebarSection$) === "chats") {
    set(openThreeColumnSearchDialog$);
    return;
  }
  const targetId =
    get(sidebarSection$) === "devices" &&
    document.activeElement?.id !== "workspace-agent-search"
      ? "workspace-agent-search"
      : "workspace-directory-search";
  set(showChatSidebar$, signal);
  await waitForBrowserPaint(signal);
  signal.throwIfAborted();
  const search =
    document.getElementById(targetId) ??
    document.getElementById("workspace-directory-search");
  if (search instanceof HTMLInputElement) {
    search.focus();
    search.select();
  }
});

const canNavigateWorkspace$ = computed((get) => {
  return get(desktopWorkspaceMode$) && get(desktopChatList$);
});

export const setupChatListShortcut$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const canSwitch = (event: KeyboardEvent) => {
      return get(canNavigateWorkspace$) && shouldHandleShortcutPress(event);
    };
    const canSwitchFromEditor = (event: KeyboardEvent) => {
      return canSwitch(event) && !sessionOwnsKeyboard(event);
    };
    const sidebarMovement = {
      allowInEditableTarget: true,
      allowedDialog: "[data-workspace-sidebar-drawer]",
      shouldHandle: (event: KeyboardEvent) => {
        return (
          get(sidebarNavigationTarget$) !== null &&
          (!get(desktopWorkspaceMode$) ||
            (!sessionOwnsKeyboard(event) &&
              !document.querySelector('[role="menu"][data-open]')))
        );
      },
    };
    const sectionBindings: NumberedShortcutBinding[] = [];
    for (const [index, section] of sidebarSections.entries()) {
      const { alt, desktop } = sidebarSectionShortcuts(index);
      const run = () => {
        set(navigateSidebar$, section);
        set(showChatSidebar$, signal);
      };
      sectionBindings.push({ action: alt, shouldHandle: canSwitch, run });
      if (desktop) {
        sectionBindings.push({
          action: desktop,
          allowInEditableTarget: true,
          shouldHandle: canSwitchFromEditor,
          run,
        });
      }
    }
    const mainTabMovement = {
      allowInEditableTarget: true,
      shouldHandle: (event: KeyboardEvent) => {
        return canSwitchFromEditor(event) && get(canUseMainTabs$);
      },
    };
    const panelTabMovement = {
      allowInEditableTarget: true,
      shouldHandle: (event: KeyboardEvent) => {
        return (
          canSwitchFromEditor(event) &&
          !(event.ctrlKey && event.getModifierState("AltGraph")) &&
          get(canToggleWorkspacePanel$)
        );
      },
    };
    setupGlobalShortcut(
      {
        numbered: sectionBindings,
        previousThread: {
          ...sidebarMovement,
          run: () => {
            return set(moveSidebarSelection$, "prev", signal);
          },
        },
        nextThread: {
          ...sidebarMovement,
          run: () => {
            return set(moveSidebarSelection$, "next", signal);
          },
        },
        searchSidebar: {
          allowInEditableTarget: true,
          shouldHandle: canSwitch,
          run: () => {
            return set(searchSidebar$, signal);
          },
        },
        switchToPreviousTab: {
          ...mainTabMovement,
          run: () => {
            return set(switchMainTab$, "prev", signal);
          },
        },
        switchToNextTab: {
          ...mainTabMovement,
          run: () => {
            return set(switchMainTab$, "next", signal);
          },
        },
        switchToPreviousPanel: {
          ...panelTabMovement,
          run: () => {
            return set(switchPanelTab$, "prev", signal);
          },
        },
        switchToNextPanel: {
          ...panelTabMovement,
          run: () => {
            return set(switchPanelTab$, "next", signal);
          },
        },
        closePanelTab: {
          allowInEditableTarget: true,
          shouldHandle: (event) => {
            return canSwitchFromEditor(event) && get(canCloseActivePanelTab$);
          },
          run: (event) => {
            return set(closeActivePanelTab$, event.target, signal);
          },
        },
        toggleChatList: {
          allowInEditableTarget: true,
          shouldHandle: () => {
            return get(desktopChatList$);
          },
          run: () => {
            set(toggleSidebarOff$, hasDrawerTrigger(), signal);
          },
        },
      },
      signal,
      {
        shortcuts: () => {
          return get(shortcuts$);
        },
      },
    );
  },
);

export const setupGlobalKeyboardShortcuts$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const actions = {
      closeTab: () => {
        return set(closeMainTab$, undefined, signal);
      },
      newChat: () => {
        if (get(mobileChatViewport$)) {
          set(navigateToNewChat$, signal);
          return;
        }
        const options = get(workspaceNewChatOptions$);
        if (options) {
          set(detachedNavigateTo$, ROUTES.home, options);
          return;
        }
        const { active, destination } = get(chatRailNavigation$);
        if (active) {
          set(showChatThreadInbox$);
        }
        set(detachedNavigateTo$, destination.pathname, destination.options);
      },
      newProject: () => {
        set(openProjectEditor$);
      },
      searchWorkspace: () => {
        set(openThreeColumnSearchDialog$);
      },
      showShortcuts: () => {
        set(setChatShortcutHelpOpen$, true);
      },
      toggleChatList: () => {
        if (get(desktopChatList$)) {
          set(toggleSidebarOff$, hasDrawerTrigger(), signal);
        }
      },
    };
    const unsubscribe = window.okouDesktop?.applicationMenu?.subscribe(
      onDomEventFn((action: DesktopMenuCommand) => {
        if (
          !signal.aborted &&
          !hasOpenDialog(document) &&
          !document.activeElement?.closest("[data-browser-session-cdp-viewer]")
        ) {
          return actions[action]();
        }
      }),
      { newProject: true },
    );
    if (unsubscribe) {
      signal.addEventListener("abort", unsubscribe, { once: true });
    }
    setupGlobalShortcut(
      {
        toggleWorkspacePanel: {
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
        togglePanelFullscreen: {
          allowInEditableTarget: true,
          shouldHandle: (event) => {
            return (
              shouldHandleShortcutPress(event) &&
              !sessionOwnsKeyboard(event) &&
              !(event.ctrlKey && event.getModifierState("AltGraph")) &&
              get(canToggleWorkspacePanelFullscreen$) &&
              hasPanelFullscreenControl()
            );
          },
          run: () => {
            return set(toggleWorkspacePanelFullscreen$, signal);
          },
        },
        newChat: {
          allowInEditableTarget: true,
          shouldHandle: shouldHandleShortcutPress,
          run: actions.newChat,
        },
        newProject: {
          allowInEditableTarget: true,
          shouldHandle: shouldHandleShortcutPress,
          run: actions.newProject,
        },
        searchWorkspace: {
          allowInEditableTarget: true,
          shouldHandle: (event) => {
            return (
              !get(desktopWorkspaceMode$) && shouldHandleShortcutPress(event)
            );
          },
          run: actions.searchWorkspace,
        },
        showShortcuts: {
          run: actions.showShortcuts,
        },
        voiceInput: {
          allowInEditableTarget: true,
          shouldHandle: () => {
            return get(rootRecordingEnabled$);
          },
          run: () => {
            return set(toggleRootVoiceShortcut$, signal);
          },
        },
      },
      signal,
      {
        shortcuts: () => {
          return get(shortcuts$);
        },
      },
    );
  },
);
