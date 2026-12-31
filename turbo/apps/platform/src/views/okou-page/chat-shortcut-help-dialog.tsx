import {
  shortcutBinding,
  type GlobalShortcutAction,
  type Shortcuts,
} from "../../lib/global-keyboard-shortcuts.ts";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { hasCurrentChatLink$ } from "../../signals/chat-page/chat-keyboard.ts";
import { canUseMainTabs$ } from "../../signals/chat-page/main-tabs.ts";
import { canToggleWorkspacePanel$ } from "../../signals/chat-page/workspace-panel-shortcut.ts";
import {
  desktopChatList$,
  sidebarNavigationTarget$,
} from "../../signals/okou-page/nav.ts";
import { desktopWorkspaceMode$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { activeRoute$ } from "../../signals/active-route.ts";
import type { RouteKey } from "../../signals/route-paths.ts";
import {
  chatShortcutHelpOpen$,
  setChatShortcutHelpOpen$,
} from "../../signals/chat-page/chat-shortcut-help.ts";
import { i18n } from "../../i18n/index.ts";
import { ShortcutHelpDialog } from "../components/shortcut-help-dialog.tsx";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";

type ShortcutLabelId =
  | "blurComposer"
  | "changeIcon"
  | "clearIcon"
  | "closePanelTab"
  | "collapseProject"
  | "copyLink"
  | "expandProject"
  | "movePinDown"
  | "movePinUp"
  | "newChat"
  | "newProject"
  | "nextSidebarItem"
  | "nextThread"
  | "openFirstThread"
  | "previousSidebarItem"
  | "previousThread"
  | "renameChat"
  | "scrollBottom"
  | "scrollTop"
  | "searchWorkspace"
  | "sendMessage"
  | "setIcon"
  | "showShortcuts"
  | "switchToNextTab"
  | "switchToPreviousTab"
  | "switchToNextPanel"
  | "switchToPreviousPanel"
  | "togglePanel"
  | "togglePanelFullscreen"
  | "toggleSidebar"
  | "togglePin"
  | "unreadOnly"
  | "voiceInput";

interface ShortcutDefinition {
  readonly key: GlobalShortcutAction | "enter" | "escape";
  readonly labelId: ShortcutLabelId;
}

interface ShortcutSectionDefinition {
  readonly titleId: ShortcutSectionTitleId;
  readonly shortcuts: readonly ShortcutDefinition[];
}

type ShortcutSectionTitleId = "composer" | "global" | "messages" | "pinned";

const GLOBAL_NAVIGATION_SHORTCUTS = [
  {
    key: "showShortcuts",
    labelId: "showShortcuts",
  },
  {
    key: "toggleChatList",
    labelId: "toggleSidebar",
  },
  {
    key: "toggleWorkspacePanel",
    labelId: "togglePanel",
  },
  {
    key: "togglePanelFullscreen",
    labelId: "togglePanelFullscreen",
  },
  { key: "switchToPreviousTab", labelId: "switchToPreviousTab" },
  { key: "switchToNextTab", labelId: "switchToNextTab" },
  { key: "switchToPreviousPanel", labelId: "switchToPreviousPanel" },
  { key: "switchToNextPanel", labelId: "switchToNextPanel" },
  { key: "closePanelTab", labelId: "closePanelTab" },
  {
    key: "newChat",
    labelId: "newChat",
  },
  { key: "newProject", labelId: "newProject" },
  {
    key: "searchWorkspace",
    labelId: "searchWorkspace",
  },
  {
    key: "toggleUnreadOnly",
    labelId: "unreadOnly",
  },
] as const satisfies readonly ShortcutDefinition[];

const WORKSPACE_SIDEBAR_SHORTCUTS = [
  { key: "previousThread", labelId: "previousSidebarItem" },
  { key: "nextThread", labelId: "nextSidebarItem" },
] as const satisfies readonly ShortcutDefinition[];

const PROJECT_FOLD_SHORTCUTS = [
  {
    key: "collapseProject",
    labelId: "collapseProject",
  },
  {
    key: "expandProject",
    labelId: "expandProject",
  },
] as const satisfies readonly ShortcutDefinition[];

const COMPOSER_SHORTCUT_SECTION = {
  titleId: "composer",
  shortcuts: [
    { key: "enter", labelId: "sendMessage" },
    { key: "voiceInput", labelId: "voiceInput" },
    { key: "escape", labelId: "blurComposer" },
  ],
} as const satisfies ShortcutSectionDefinition;

const PINNED_SHORTCUT_SECTION = {
  titleId: "pinned",
  shortcuts: [
    {
      key: "moveChatPinUp",
      labelId: "movePinUp",
    },
    {
      key: "moveChatPinDown",
      labelId: "movePinDown",
    },
  ],
} as const satisfies ShortcutSectionDefinition;

const CHAT_THREAD_SHORTCUT_SECTIONS = [
  {
    titleId: "global",
    shortcuts: [
      ...GLOBAL_NAVIGATION_SHORTCUTS,
      { key: "copyLink", labelId: "copyLink" },
      {
        key: "rename",
        labelId: "renameChat",
      },
      {
        key: "toggleChatPin",
        labelId: "togglePin",
      },
      { key: "changeIcon", labelId: "changeIcon" },
      { key: { group: "threadIcon", digit: 1 }, labelId: "setIcon" },
      { key: { group: "threadIcon", digit: 0 }, labelId: "clearIcon" },
    ],
  },
  {
    titleId: "messages",
    shortcuts: [
      { key: "scrollTop", labelId: "scrollTop" },
      { key: "scrollBottom", labelId: "scrollBottom" },
      { key: "previousThread", labelId: "previousThread" },
      { key: "nextThread", labelId: "nextThread" },
      ...PROJECT_FOLD_SHORTCUTS,
    ],
  },
  PINNED_SHORTCUT_SECTION,
  COMPOSER_SHORTCUT_SECTION,
] as const satisfies readonly ShortcutSectionDefinition[];

const AGENT_CHAT_SHORTCUT_SECTIONS = [
  {
    titleId: "global",
    shortcuts: [
      ...GLOBAL_NAVIGATION_SHORTCUTS,
      { key: "nextThread", labelId: "openFirstThread" },
    ],
  },
  PINNED_SHORTCUT_SECTION,
  COMPOSER_SHORTCUT_SECTION,
] as const satisfies readonly ShortcutSectionDefinition[];

const PROJECT_SHORTCUT_SECTIONS = [
  {
    titleId: "global",
    shortcuts: [...GLOBAL_NAVIGATION_SHORTCUTS, ...PROJECT_FOLD_SHORTCUTS],
  },
  PINNED_SHORTCUT_SECTION,
] as const satisfies readonly ShortcutSectionDefinition[];

const SIDEBAR_SHORTCUT_SECTIONS = [
  { titleId: "global", shortcuts: GLOBAL_NAVIGATION_SHORTCUTS },
  PINNED_SHORTCUT_SECTION,
] as const satisfies readonly ShortcutSectionDefinition[];

function shortcutSectionsForRoute(
  route: RouteKey | null,
): readonly ShortcutSectionDefinition[] {
  if (route === "chat") {
    return CHAT_THREAD_SHORTCUT_SECTIONS;
  }
  if (route === "home") {
    return AGENT_CHAT_SHORTCUT_SECTIONS;
  }
  if (route === "project") {
    return PROJECT_SHORTCUT_SECTIONS;
  }
  return SIDEBAR_SHORTCUT_SECTIONS;
}

function translatedSectionTitles(): Readonly<
  Record<ShortcutSectionTitleId, string>
> {
  return {
    composer: i18n.t(($) => {
      return $.appShell.shortcutHelp.sections.composer;
    }),
    global: i18n.t(($) => {
      return $.appShell.shortcutHelp.sections.global;
    }),
    messages: i18n.t(($) => {
      return $.appShell.shortcutHelp.sections.messages;
    }),
    pinned: i18n.t(($) => {
      return $.chat.sidebar.pinned;
    }),
  };
}

function translatedShortcutLabels(): Readonly<Record<ShortcutLabelId, string>> {
  return {
    blurComposer: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.blurComposer;
    }),
    changeIcon: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.changeIcon;
    }),
    clearIcon: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.clearIcon;
    }),
    collapseProject: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.collapseProject;
    }),
    copyLink: i18n.t(($) => {
      return $.chat.resources.copyLink;
    }),
    expandProject: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.expandProject;
    }),
    movePinDown: i18n.t(($) => {
      return $.chat.sidebar.movePinDown;
    }),
    movePinUp: i18n.t(($) => {
      return $.chat.sidebar.movePinUp;
    }),
    newChat: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.newChat;
    }),
    newProject: i18n.t(($) => {
      return $.projects.create;
    }),
    nextSidebarItem: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.nextSidebarItem;
    }),
    nextThread: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.nextThread;
    }),
    openFirstThread: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.openFirstThread;
    }),
    previousSidebarItem: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.previousSidebarItem;
    }),
    previousThread: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.previousThread;
    }),
    renameChat: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.renameChat;
    }),
    scrollBottom: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.scrollBottom;
    }),
    scrollTop: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.scrollTop;
    }),
    searchWorkspace: i18n.t(($) => {
      return $.appShell.sidebar.searchWorkspace;
    }),
    sendMessage: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.sendMessage;
    }),
    setIcon: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.setIcon;
    }),
    showShortcuts: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.showShortcuts;
    }),
    switchToNextTab: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToNextTab;
    }),
    switchToPreviousTab: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToPreviousTab;
    }),
    switchToNextPanel: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToNextPanel;
    }),
    switchToPreviousPanel: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToPreviousPanel;
    }),
    closePanelTab: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.closePanelTab;
    }),
    togglePanel: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.togglePanel;
    }),
    togglePanelFullscreen: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.togglePanelFullscreen;
    }),
    toggleSidebar: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.toggleSidebar;
    }),
    togglePin: i18n.t(($) => {
      return $.appShell.shortcutHelp.shortcuts.togglePin;
    }),
    unreadOnly: i18n.t(($) => {
      return $.chat.sidebar.unreadOnly;
    }),
    voiceInput: i18n.t(($) => {
      return $.chat.voice.input;
    }),
  };
}

interface ShortcutContext {
  readonly desktopChatList: boolean;
  readonly workspaceMode: boolean;
  readonly canNavigateSidebar: boolean;
  readonly canUseMainTabs: boolean;
  readonly canTogglePanel: boolean;
  readonly hasCurrentChatLink: boolean;
}

function localizeShortcutSections(
  sections: readonly ShortcutSectionDefinition[],
  bindings: Shortcuts,
  context: ShortcutContext,
) {
  const sectionTitles = translatedSectionTitles();
  const shortcutLabels = translatedShortcutLabels();
  return sections.map((section) => {
    const shortcuts =
      context.workspaceMode &&
      context.canNavigateSidebar &&
      section.titleId === "global"
        ? [...section.shortcuts, ...WORKSPACE_SIDEBAR_SHORTCUTS]
        : section.shortcuts;
    return {
      title: sectionTitles[section.titleId],
      shortcuts: shortcuts
        .filter((shortcut) => {
          if (
            shortcut.labelId === "previousThread" ||
            shortcut.labelId === "nextThread" ||
            shortcut.labelId === "openFirstThread"
          ) {
            return !context.workspaceMode && context.canNavigateSidebar;
          }
          if (shortcut.labelId === "newProject") {
            return bindings.newProject.binding !== "";
          }
          if (shortcut.labelId === "copyLink") {
            return (
              context.hasCurrentChatLink && bindings.copyLink.binding !== ""
            );
          }
          if (
            shortcut.labelId === "switchToPreviousTab" ||
            shortcut.labelId === "switchToNextTab"
          ) {
            return context.canUseMainTabs;
          }
          if (
            shortcut.labelId === "togglePanel" ||
            shortcut.labelId === "togglePanelFullscreen"
          ) {
            return context.canTogglePanel;
          }
          if (
            shortcut.labelId === "switchToPreviousPanel" ||
            shortcut.labelId === "switchToNextPanel" ||
            shortcut.labelId === "closePanelTab"
          ) {
            return (
              context.workspaceMode &&
              context.desktopChatList &&
              context.canTogglePanel
            );
          }
          return (
            context.desktopChatList || shortcut.labelId !== "toggleSidebar"
          );
        })
        .map((shortcut) => {
          const key =
            shortcut.labelId === "searchWorkspace" && context.workspaceMode
              ? "searchSidebar"
              : shortcut.key;
          return {
            key:
              key === "enter" || key === "escape"
                ? key
                : shortcutBinding(key, bindings),
            label: shortcutLabels[shortcut.labelId],
          };
        })
        .filter((shortcut) => {
          return shortcut.key !== "";
        }),
    };
  });
}

export function ChatShortcutHelpDialog() {
  const { t } = useTranslation();

  const bindings = useGet(shortcuts$);
  const shortcutHelpOpen = useGet(chatShortcutHelpOpen$);
  const setShortcutHelpOpen = useSet(setChatShortcutHelpOpen$);
  const activeRoute = useGet(activeRoute$);
  const hasCurrentChatLink = useGet(hasCurrentChatLink$);
  const canUseMainTabs = useGet(canUseMainTabs$);
  const canTogglePanel = useGet(canToggleWorkspacePanel$);
  const desktopChatList = useGet(desktopChatList$);
  const workspaceMode = useGet(desktopWorkspaceMode$);
  const canNavigateSidebar = useGet(sidebarNavigationTarget$) !== null;
  const shortcutSections = () => {
    return localizeShortcutSections(
      shortcutSectionsForRoute(activeRoute),
      bindings,
      {
        desktopChatList,
        workspaceMode,
        canNavigateSidebar,
        canUseMainTabs,
        canTogglePanel,
        hasCurrentChatLink,
      },
    );
  };

  return (
    <ShortcutHelpDialog
      open={shortcutHelpOpen}
      onOpenChange={setShortcutHelpOpen}
      description={t(($) => {
        return $.appShell.shortcutHelp.description;
      })}
      sections={shortcutSections}
    />
  );
}
