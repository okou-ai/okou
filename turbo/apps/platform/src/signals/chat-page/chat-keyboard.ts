import { command, computed } from "ccstate";
import { isEditableTarget, matchShortcut } from "@okouai/ui";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-panes.ts";
import type { createChatListNavigation } from "./chat-list-navigation.ts";
import { threadRowKey } from "./chat-thread-list-rows.ts";
import type { ChatPanelSignals } from "./chat-panel-signals.ts";
import { pinChatThread$, unpinChatThread$ } from "./chat-event.ts";
import { setChatThreadArchivedWithFeedback$ } from "./chat-thread-archive.ts";
import {
  changeThreadEmoji$,
  openRenameChatThreadDialogFromThreadMeta$,
} from "./chat-thread-rename.ts";
import { chatThreadMetaMap$ } from "./chat-thread-event-sourcing.ts";
import { CHAT_THREAD_EMOJI_OPTIONS } from "./chat-thread-title.ts";
import { onRef } from "../utils.ts";
import { writeToClipboard } from "../okou-page/clipboard.ts";
import { openChatThreadEmojiMenu$ } from "../okou-page/sidebar-state.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import {
  setupGlobalShortcut,
  type GlobalShortcutBindings,
} from "../../lib/setup-global-shortcut.ts";
import { COMPOSER_VOICE_INPUT_SHORTCUT } from "../../lib/composer-voice-input-shortcut.ts";
import { projectActionShortcutId } from "../../lib/list-shortcut-owner.ts";
import { GLOBAL_KEYBOARD_SHORTCUTS } from "../../lib/global-keyboard-shortcuts.ts";

type ChatThreadPane = "main" | "side";

export const hasCurrentChatLink$ = computed((get) => {
  const thread = get(currentLeftThread$);
  return thread !== null && thread.threadId === get(currentChatThreadId$);
});

function isPlainArrowScroll(event: KeyboardEvent): boolean {
  return matchShortcut("arrowup", event) || matchShortcut("arrowdown", event);
}

function containerContainsTarget(
  container: HTMLElement | null,
  target: EventTarget | null,
): boolean {
  return target instanceof Node && container?.contains(target) === true;
}

function isKeyboardScrollBlockedTarget(target: EventTarget | null): boolean {
  if (isEditableTarget(target)) {
    return true;
  }
  if (!(target instanceof HTMLElement)) {
    return false;
  }
  return target.closest('[role="dialog"]') !== null;
}

function isChatPageTarget(root: HTMLElement, target: EventTarget | null) {
  const doc = root.ownerDocument;
  return (
    target === doc ||
    target === doc.body ||
    target === doc.documentElement ||
    containerContainsTarget(root, target)
  );
}

function isKeyboardScrollAllowedTarget(
  root: HTMLElement,
  target: EventTarget | null,
): boolean {
  return (
    !isKeyboardScrollBlockedTarget(target) && isChatPageTarget(root, target)
  );
}

function resolveKeyboardScrollThread(
  leftThread: ChatPanelSignals | null,
  rightThread: ChatPanelSignals | null,
  threadId: string | null,
): ChatPanelSignals | null {
  if (threadId === rightThread?.threadId) {
    return rightThread;
  }
  if (threadId === leftThread?.threadId) {
    return leftThread;
  }
  return leftThread;
}

function containingChatThread(
  target: EventTarget | null,
  leftThread: ChatPanelSignals | null,
  rightThread: ChatPanelSignals | null,
  containerElForThread: (thread: ChatPanelSignals) => HTMLElement | null,
): ChatPanelSignals | null {
  if (
    rightThread &&
    containerContainsTarget(containerElForThread(rightThread), target)
  ) {
    return rightThread;
  }
  if (
    leftThread &&
    containerContainsTarget(containerElForThread(leftThread), target)
  ) {
    return leftThread;
  }
  return null;
}

function paneForThread(
  leftThread: ChatPanelSignals | null,
  rightThread: ChatPanelSignals | null,
  thread: ChatPanelSignals | null,
): ChatThreadPane | null {
  if (!thread) {
    return null;
  }
  if (thread.threadId === rightThread?.threadId) {
    return "side";
  }
  if (thread.threadId === leftThread?.threadId) {
    return "main";
  }
  return null;
}

interface ChatPageShortcutActions {
  canCopyLink: (event: KeyboardEvent) => boolean;
  canToggleThreadState: (event: KeyboardEvent) => boolean;
  clearEmoji: () => void | Promise<void>;
  openEmojiMenu: () => void | Promise<void>;
  renameThread: (event: KeyboardEvent) => void | Promise<void>;
  navigateNext: () => void | Promise<void>;
  navigatePrev: () => void | Promise<void>;
  scrollBottom: () => void | Promise<void>;
  scrollTop: () => void | Promise<void>;
  setEmoji: (emoji: string) => void | Promise<void>;
  toggleVoiceInput: () => void | Promise<void>;
  toggleThreadPin: (event: KeyboardEvent) => void | Promise<void>;
  toggleThreadArchive: (event: KeyboardEvent) => void | Promise<void>;
}

interface ChatPageShortcutSetup {
  root: HTMLElement;
  focusedThread: () => ChatPanelSignals | null;
  navigateFocusedThread: (direction: "prev" | "next") => void | Promise<void>;
}

function menuThreadId(target: EventTarget | null): string | null {
  if (!(target instanceof Element)) {
    return null;
  }
  return (
    target.closest<HTMLElement>("[data-chat-thread-menu-thread-id]")?.dataset
      .chatThreadMenuThreadId ?? null
  );
}

const setupChatPageShortcutActions$ = command(
  (
    { get, set },
    { root, focusedThread, navigateFocusedThread }: ChatPageShortcutSetup,
    rootSignal: AbortSignal,
    signal: AbortSignal,
  ) => {
    setupGlobalShortcut(
      createChatPageShortcutBindings({
        canCopyLink: (event) => {
          return (
            get(hasCurrentChatLink$) &&
            GLOBAL_KEYBOARD_SHORTCUTS.copyLink.isEnabled() &&
            isChatPageTarget(root, event.target)
          );
        },
        canToggleThreadState: (event) => {
          return !event.isComposing && event.keyCode !== 229;
        },
        clearEmoji: async () => {
          const thread = focusedThread();
          if (thread) {
            await set(changeThreadEmoji$, thread.threadId, null, signal);
          }
        },
        openEmojiMenu: () => {
          const thread = focusedThread();
          if (thread) {
            set(openChatThreadEmojiMenu$, {
              threadId: thread.threadId,
              title: get(thread.threadMeta$)?.title,
            });
          }
        },
        renameThread: async (event) => {
          const thread = focusedThread();
          const threadId =
            menuThreadId(event.target) ??
            thread?.threadId ??
            get(currentChatThreadId$);
          if (threadId) {
            const threadMeta =
              thread?.threadId === threadId
                ? get(thread.threadMeta$)
                : (get(chatThreadMetaMap$).get(threadId) ?? null);
            await set(
              openRenameChatThreadDialogFromThreadMeta$,
              { threadId, title: threadMeta?.title },
              signal,
            );
          }
        },
        navigateNext: () => {
          return navigateFocusedThread("next");
        },
        navigatePrev: () => {
          return navigateFocusedThread("prev");
        },
        scrollBottom: async () => {
          const thread = focusedThread();
          if (thread) {
            await set(thread.scrollToBottom$, signal);
          }
        },
        scrollTop: async () => {
          const thread = focusedThread();
          if (thread) {
            await set(thread.scrollToTop$, signal);
          }
        },
        setEmoji: async (emoji) => {
          const thread = focusedThread();
          if (thread) {
            await set(changeThreadEmoji$, thread.threadId, emoji, signal);
          }
        },
        toggleVoiceInput: () => {
          const thread = focusedThread();
          if (thread) {
            set(thread.composer.voice.toggle$);
          }
        },
        toggleThreadPin: async (event) => {
          if (event.repeat) {
            return;
          }
          const thread = focusedThread();
          const threadId = menuThreadId(event.target) ?? thread?.threadId;
          if (threadId) {
            await set(
              get(chatThreadMetaMap$).get(threadId)?.pinnedAt
                ? unpinChatThread$
                : pinChatThread$,
              threadId,
              signal,
            );
          }
        },
        toggleThreadArchive: async (event) => {
          if (event.repeat) {
            return;
          }
          const thread = focusedThread();
          const threadId = menuThreadId(event.target) ?? thread?.threadId;
          if (threadId) {
            await set(
              setChatThreadArchivedWithFeedback$,
              {
                threadId,
                archived: !get(chatThreadMetaMap$).get(threadId)?.archived,
              },
              rootSignal,
            );
          }
        },
      }),
      signal,
      { doc: root.ownerDocument },
    );
  },
);

function createEmojiShortcutBindings({
  clearEmoji,
  setEmoji,
}: {
  clearEmoji: () => void | Promise<void>;
  setEmoji: (emoji: string) => void | Promise<void>;
}): GlobalShortcutBindings {
  return {
    ...(Object.fromEntries(
      CHAT_THREAD_EMOJI_OPTIONS.map((option, index) => {
        return [
          `ctrl+shift+${index + 1}`,
          {
            allowInEditableTarget: true,
            run: async () => {
              await setEmoji(option.emoji);
            },
          },
        ];
      }),
    ) as GlobalShortcutBindings),
    "ctrl+shift+0": {
      allowInEditableTarget: true,
      run: clearEmoji,
    },
  };
}

function createChatPageShortcutBindings({
  canCopyLink,
  canToggleThreadState,
  clearEmoji,
  openEmojiMenu,
  renameThread,
  navigateNext,
  navigatePrev,
  scrollBottom,
  scrollTop,
  setEmoji,
  toggleVoiceInput,
  toggleThreadPin,
  toggleThreadArchive,
}: ChatPageShortcutActions): GlobalShortcutBindings {
  const canRenameOrArchiveThread = (event: KeyboardEvent) => {
    return (
      canToggleThreadState(event) &&
      projectActionShortcutId(event.target) === null
    );
  };
  return {
    [GLOBAL_KEYBOARD_SHORTCUTS.copyLink.binding]: {
      allowInEditableTarget: true,
      shouldHandle: canCopyLink,
      run: async () => {
        await writeToClipboard(window.location.href);
      },
    },
    "shift+f2": {
      allowInEditableTarget: true,
      run: openEmojiMenu,
    },
    [GLOBAL_KEYBOARD_SHORTCUTS.rename.binding]: {
      allowInEditableTarget: true,
      shouldHandle: canRenameOrArchiveThread,
      run: renameThread,
    },
    "mod+shift+arrowup": {
      allowInEditableTarget: true,
      run: navigatePrev,
    },
    "mod+shift+arrowdown": {
      allowInEditableTarget: true,
      run: navigateNext,
    },
    [GLOBAL_KEYBOARD_SHORTCUTS.toggleChatPin.binding]: {
      allowInEditableTarget: true,
      shouldHandle: canToggleThreadState,
      run: toggleThreadPin,
    },
    [GLOBAL_KEYBOARD_SHORTCUTS.toggleArchive.binding]: {
      allowInEditableTarget: true,
      shouldHandle: canRenameOrArchiveThread,
      run: toggleThreadArchive,
    },
    [COMPOSER_VOICE_INPUT_SHORTCUT]: {
      allowInEditableTarget: true,
      run: toggleVoiceInput,
    },
    "mod+arrowup": {
      allowInEditableTarget: true,
      run: scrollTop,
    },
    "mod+arrowdown": {
      allowInEditableTarget: true,
      run: scrollBottom,
    },
    ...createEmojiShortcutBindings({ clearEmoji, setEmoji }),
  };
}

export function createChatKeyboardScrollRoot(
  navigateChatList$: ReturnType<typeof createChatListNavigation>,
  rootSignal: AbortSignal,
) {
  return onRef(
    command(({ get, set }, el: HTMLElement, signal: AbortSignal) => {
      let activeThreadId: string | null = null;
      const doc = el.ownerDocument;

      const containingThread = (target: EventTarget | null) => {
        return containingChatThread(
          target,
          get(currentLeftThread$),
          get(currentRightThread$),
          (thread) => {
            return get(thread.containerEl$);
          },
        );
      };
      const markActiveThread = (event: Event) => {
        activeThreadId = containingThread(event.target)?.threadId ?? null;
      };
      const focusedThread = () => {
        return containingThread(doc.activeElement) ?? get(currentLeftThread$);
      };
      const navigateAdjacentChatThread = async (
        pane: ChatThreadPane,
        direction: "prev" | "next",
      ) => {
        const leftThread = get(currentLeftThread$);
        const rightThread = get(currentRightThread$);
        const currentId =
          pane === "main" ? leftThread?.threadId : rightThread?.threadId;
        if (!currentId) {
          return;
        }
        const otherPaneThreadId =
          pane === "main" ? rightThread?.threadId : leftThread?.threadId;
        await set(
          navigateChatList$,
          {
            currentKey: threadRowKey(currentId),
            direction,
            pane: pane === "main" ? "main" : "side",
            excludedThreadId: otherPaneThreadId ?? null,
          },
          signal,
        );
      };
      const navigateFocusedThread = (direction: "prev" | "next") => {
        const pane = paneForThread(
          get(currentLeftThread$),
          get(currentRightThread$),
          focusedThread(),
        );
        if (!pane) {
          return;
        }
        return navigateAdjacentChatThread(pane, direction);
      };

      doc.addEventListener("focusin", markActiveThread, { signal });
      doc.addEventListener("pointerdown", markActiveThread, { signal });
      doc.addEventListener("pointerover", markActiveThread, { signal });
      set(
        setupChatPageShortcutActions$,
        {
          root: el,
          focusedThread,
          navigateFocusedThread,
        },
        rootSignal,
        signal,
      );
      doc.addEventListener(
        "keydown",
        (event) => {
          if (event.defaultPrevented) {
            return;
          }
          if (
            !isPlainArrowScroll(event) ||
            (!isKeyboardScrollAllowedTarget(el, event.target) &&
              (isKeyboardScrollBlockedTarget(event.target) ||
                !containingThread(event.target)))
          ) {
            return;
          }
          const thread = resolveKeyboardScrollThread(
            get(currentLeftThread$),
            get(currentRightThread$),
            containingThread(event.target)?.threadId ?? activeThreadId,
          );
          const scrollContainer = thread
            ? get(thread.containerEl$)?.querySelector("[data-scroll-container]")
            : null;
          if (scrollContainer instanceof HTMLElement) {
            scrollContainer.focus({ preventScroll: true });
          }
        },
        { signal },
      );
    }),
  );
}
