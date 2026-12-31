import type { ShortcutAction } from "@okouai/api-contracts/validators/keyboard-shortcuts";
import type { TFunction } from "i18next";

export type KeyboardAction = ShortcutAction | "sendMessage";

/** What each shortcut does, in the language `t` speaks. */
export function shortcutActionLabels(
  t: TFunction<"common">,
): Record<KeyboardAction, string> {
  return {
    searchSidebar: t(($) => {
      return $.settings.shortcuts.sidebar;
    }),
    searchWorkspace: t(($) => {
      return $.appShell.sidebar.searchWorkspace;
    }),
    toggleChatList: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.toggleSidebar;
    }),
    toggleWorkspacePanel: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.togglePanel;
    }),
    togglePanelFullscreen: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.togglePanelFullscreen;
    }),
    switchToPreviousTab: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToPreviousTab;
    }),
    switchToNextTab: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToNextTab;
    }),
    switchToPreviousPanel: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToPreviousPanel;
    }),
    switchToNextPanel: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToNextPanel;
    }),
    closePanelTab: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.closePanelTab;
    }),
    showShortcuts: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.showShortcuts;
    }),
    sendMessage: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.sendMessage;
    }),
    newChat: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.newChat;
    }),
    copyLink: t(($) => {
      return $.chat.resources.copyLink;
    }),
    rename: t(($) => {
      return $.settings.shortcuts.rename;
    }),
    toggleChatPin: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.togglePin;
    }),
    toggleUnreadOnly: t(($) => {
      return $.settings.shortcuts.unread;
    }),
    toggleArchive: t(($) => {
      return $.settings.shortcuts.archive;
    }),
    newProject: t(($) => {
      return $.projects.create;
    }),
    collapseProject: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.collapseProject;
    }),
    expandProject: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.expandProject;
    }),
    moveChatPinUp: t(($) => {
      return $.chat.sidebar.movePinUp;
    }),
    moveChatPinDown: t(($) => {
      return $.chat.sidebar.movePinDown;
    }),
  };
}
