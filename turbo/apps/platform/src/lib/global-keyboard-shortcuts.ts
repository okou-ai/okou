import { isStandalonePwa } from "./keyboard-dismiss-gesture.ts";

function isInstalledApp() {
  return window.okouDesktop !== undefined || isStandalonePwa();
}

export const GLOBAL_KEYBOARD_SHORTCUTS = {
  showShortcuts: {
    binding: "shift+/",
    ariaKeyShortcuts: "Shift+?",
  },
  searchWorkspace: {
    binding: "mod+shift+f",
    ariaKeyShortcuts: "Meta+Shift+F Control+Shift+F",
  },
  searchSidebar: {
    binding: "mod+k",
    ariaKeyShortcuts: "Meta+K Control+K",
  },
  get newChat() {
    return isInstalledApp()
      ? { binding: "mod+n", ariaKeyShortcuts: "Meta+N Control+N" }
      : {
          binding: "mod+shift+o",
          ariaKeyShortcuts: "Meta+Shift+O Control+Shift+O",
        };
  },
  newProject: {
    binding: "mod+shift+n",
    ariaKeyShortcuts: "Meta+Shift+N Control+Shift+N",
    isEnabled: isInstalledApp,
  },
  copyLink: {
    binding: "mod+l",
    ariaKeyShortcuts: "Meta+L Control+L",
    isEnabled: isInstalledApp,
  },
  toggleChatList: {
    binding: "mod+b",
    ariaKeyShortcuts: "Meta+B Control+B",
  },
  toggleWorkspacePanel: {
    binding: "mod+shift+b",
    ariaKeyShortcuts: "Meta+Shift+B Control+Shift+B",
  },
  togglePanelPin: {
    binding: "mod+alt+s",
    ariaKeyShortcuts: "Meta+Alt+S Control+Alt+S",
  },
  toggleUnreadOnly: {
    binding: "mod+shift+u",
    ariaKeyShortcuts: "Meta+Shift+U Control+Shift+U",
  },
  rename: {
    binding: "f2",
    ariaKeyShortcuts: "F2",
  },
  toggleChatPin: {
    binding: "mod+shift+d",
    ariaKeyShortcuts: "Meta+Shift+D Control+Shift+D",
  },
  moveChatPinUp: {
    binding: "alt+shift+arrowup",
    ariaKeyShortcuts: "Alt+Shift+ArrowUp",
  },
  moveChatPinDown: {
    binding: "alt+shift+arrowdown",
    ariaKeyShortcuts: "Alt+Shift+ArrowDown",
  },
  toggleArchive: {
    binding: "mod+shift+x",
    ariaKeyShortcuts: "Meta+Shift+X Control+Shift+X",
  },
  collapseProject: {
    binding: "mod+shift+arrowleft",
    ariaKeyShortcuts: "Meta+Shift+ArrowLeft Control+Shift+ArrowLeft",
  },
  expandProject: {
    binding: "mod+shift+arrowright",
    ariaKeyShortcuts: "Meta+Shift+ArrowRight Control+Shift+ArrowRight",
  },
} as const;
