import { setThreeColumnSearchOpen$ } from "../okou-page/sidebar-state.ts";
import { command, computed, state } from "ccstate";
import { activeRoute$ } from "../active-route.ts";
import { desktopChatList$, showChatSidebar$ } from "../okou-page/nav.ts";
import {
  expandProject$,
  restoreProjectExpansion$,
} from "../projects/project-expansion.ts";
import { selectedProjectId$ } from "../projects/project-navigation.ts";
import {
  desktopWorkspaceMode$,
  type SidebarNavigationDirection,
} from "../okou-page/workspace-sidebar-mode.ts";
import {
  currentChatThreadId$,
  currentChatThreadList$,
  currentChatThreadNavigationList$,
} from "../chat-thread-list.ts";
import {
  detachedNavigateTo$,
  navigateSidebar$,
  pathname$,
  sidebarSection$,
} from "../route.ts";
import { sideChatId$ } from "./panel-location.ts";
import { ROUTES } from "../route-paths.ts";
import { resetSignal, waitForBrowserPaint } from "../utils.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-panes.ts";
import {
  loadLeftThread$,
  loadRightThread$,
} from "./chat-thread-pane-navigation.ts";
import {
  projectIdOfRowKey,
  projectRowKey,
  threadIdOfRowKey,
  threadRowKey,
} from "./chat-thread-list-rows.ts";
import { scrollToChatListRow$ } from "./sidebar-chat-thread-scroll.ts";

// Only a same-tab chat reference asks to override a saved Project fold.
// Consume the request before loading the destination so Back cannot replay it.
const linkedThreadId$ = state<string | null>(null);
export const prepareChatLink$ = command(({ set }, threadId: string) => {
  set(linkedThreadId$, threadId);
});

const revealLinkedChatThread$ = command(
  async ({ get, set }, threadId: string, signal: AbortSignal) => {
    const source = get(currentChatThreadList$);
    const list = await source;
    signal.throwIfAborted();
    const [rows, projectThreads] = await Promise.all([
      get(list.rows$),
      get(list.projectThreads$),
    ]);
    signal.throwIfAborted();
    if (
      get(currentChatThreadList$) !== source ||
      get(currentChatThreadId$) !== threadId
    ) {
      return;
    }
    // The filter applies to Project members even when the Project is folded.
    // Its own row must also be present (e.g. the Project may be archived).
    const projectId = projectThreads.find((thread) => {
      return thread.id === threadId;
    })?.projectId;
    const key = projectId ? projectRowKey(projectId) : threadRowKey(threadId);
    const target = rows.find((row) => {
      return row.key === key;
    });
    if (!target) {
      return;
    }
    const expanding = target.kind === "project" && !target.expanded;
    if (expanding) {
      set(expandProject$, target.projectId);
    }
    if (get(desktopChatList$)) {
      set(navigateSidebar$, "chats");
      set(showChatSidebar$, signal);
      if (expanding) {
        // Until the expanded rows commit the old scroll height can clamp the jump.
        await waitForBrowserPaint(signal);
        signal.throwIfAborted();
      }
      await set(
        scrollToChatListRow$,
        { key: threadRowKey(threadId), align: "bottom" },
        signal,
      );
    }
  },
);

export const restoreChatListOnVisit$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const linkedId = get(linkedThreadId$);
    set(linkedThreadId$, null);
    if (get(activeRoute$) === "project") {
      return false;
    }
    await set(restoreProjectExpansion$, signal);
    signal.throwIfAborted();
    if (!linkedId || linkedId !== get(currentChatThreadId$)) {
      return false;
    }
    await set(revealLinkedChatThread$, linkedId, signal);
    return true;
  },
);

export const openThreadFromSearch$ = command(({ set }, threadId: string) => {
  set(setThreeColumnSearchOpen$, false);
  set(detachedNavigateTo$, ROUTES.chat, { pathParams: { threadId } });
});

/** My Okou's New chat entry, whose page is the chat page at `/`. */
const NEW_CHAT_ENTRY_KEY = "entry:new-chat";
/** The For you entry below New chat. */
const FOR_YOU_ENTRY_KEY = "entry:for-you";

/**
 * The entries above the list's scroll viewport, in the order they appear.
 * Keyboard navigation passes them like rows, and filters never hide them.
 */
const entryKeys$ = computed((get) => {
  // In Workspace, New chat lives in the toolbar, outside the list.
  return get(desktopWorkspaceMode$)
    ? [FOR_YOU_ENTRY_KEY]
    : [NEW_CHAT_ENTRY_KEY, FOR_YOU_ENTRY_KEY];
});

/**
 * The nearest visible list item from the current position. A current item that
 * a fold, filter or archive hides keeps its place in the complete order, so
 * navigation continues from where it stood. Without a current item, moving
 * down enters at the first visible item and up enters at the last.
 */
function findAdjacentListedKey({
  currentKey,
  direction,
  orderedKeys,
  listedKeys,
  selectable,
}: {
  currentKey: string | null;
  direction: SidebarNavigationDirection;
  orderedKeys: readonly string[];
  listedKeys: readonly string[];
  selectable: (key: string) => boolean;
}): string | undefined {
  const currentIndex =
    currentKey === null
      ? direction === "prev"
        ? orderedKeys.length
        : -1
      : orderedKeys.indexOf(currentKey);
  if (currentKey !== null && currentIndex === -1) {
    return undefined;
  }
  const listed = new Set(listedKeys);
  const step = direction === "prev" ? -1 : 1;
  for (
    let index = currentIndex + step;
    index >= 0 && index < orderedKeys.length;
    index += step
  ) {
    const candidate = orderedKeys[index];
    if (
      candidate !== undefined &&
      listed.has(candidate) &&
      selectable(candidate)
    ) {
      return candidate;
    }
  }
  return undefined;
}

const currentChatListKey$ = computed((get) => {
  const threadId = get(currentChatThreadId$);
  if (threadId) {
    return threadRowKey(threadId);
  }
  const projectId = get(selectedProjectId$);
  if (projectId) {
    return projectRowKey(projectId);
  }
  if (get(activeRoute$) === "forYou") {
    return FOR_YOU_ENTRY_KEY;
  }
  return get(desktopWorkspaceMode$) ? null : NEW_CHAT_ENTRY_KEY;
});

// A split chat navigates the focused pane and skips the other pane's chat.
const chatNavigationOrigin$ = command(({ get }) => {
  const left = get(currentLeftThread$);
  const right = get(currentRightThread$);
  if (
    left &&
    right &&
    get(right.containerEl$)?.contains(document.activeElement)
  ) {
    return {
      side: true,
      currentKey: threadRowKey(right.threadId),
      excludedKey: threadRowKey(left.threadId),
    };
  }
  return {
    side: false,
    currentKey: get(currentChatListKey$),
    excludedKey: left && right ? threadRowKey(right.threadId) : null,
  };
});

// One selection can outlive its page, but a newer shortcut supersedes it.
export function createChatListNavigation(rootSignal: AbortSignal) {
  const resetSelection$ = resetSignal();
  return command(
    async (
      { get, set },
      direction: SidebarNavigationDirection,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      rootSignal.throwIfAborted();
      const selection = set(resetSelection$, rootSignal);
      const path = get(pathname$);
      const sideChat = get(sideChatId$);
      const section = get(sidebarSection$);
      const { side, currentKey, excludedKey } = set(chatNavigationOrigin$);
      const navigation = await get(currentChatThreadNavigationList$);
      signal.throwIfAborted();
      selection.throwIfAborted();
      // Either pane may have changed chats during the lookup.
      if (
        get(pathname$) !== path ||
        get(sideChatId$) !== sideChat ||
        get(sidebarSection$) !== section
      ) {
        return;
      }
      const entryKeys = get(entryKeys$);
      const targetKey = findAdjacentListedKey({
        currentKey,
        direction,
        orderedKeys: [...entryKeys, ...navigation.orderedKeys],
        listedKeys: [...entryKeys, ...navigation.listedKeys],
        // The entry and Project pages only open in the main pane.
        selectable: (key) => {
          return (
            key !== excludedKey && (!side || threadIdOfRowKey(key) !== null)
          );
        },
      });
      if (!targetKey) {
        return;
      }
      // The entries sit above the scroll viewport, so reaching one scrolls
      // nothing.
      if (targetKey === NEW_CHAT_ENTRY_KEY) {
        set(detachedNavigateTo$, ROUTES.home);
        return;
      }
      if (targetKey === FOR_YOU_ENTRY_KEY) {
        set(detachedNavigateTo$, ROUTES.forYou);
        return;
      }
      const projectId = projectIdOfRowKey(targetKey);
      const threadId = threadIdOfRowKey(targetKey);
      if (projectId) {
        set(detachedNavigateTo$, ROUTES.project, { pathParams: { projectId } });
      } else if (threadId && !side && get(currentLeftThread$)) {
        set(loadLeftThread$, threadId);
      } else if (threadId && !side) {
        // A page without chat panes, such as a Project, opens the chat plainly.
        set(detachedNavigateTo$, ROUTES.chat, { pathParams: { threadId } });
      } else if (threadId) {
        set(loadRightThread$, threadId);
      }
      // The selection outlives the page it leaves, so its scroll belongs to the
      // app root.
      await set(
        scrollToChatListRow$,
        {
          key: targetKey,
          align: direction === "next" ? "bottom" : "top",
        },
        selection,
      );
    },
  );
}
