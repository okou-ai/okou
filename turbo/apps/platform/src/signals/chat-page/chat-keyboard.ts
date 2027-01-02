import { command, computed } from "ccstate";
import { isEditableTarget, matchShortcut } from "@okouai/ui";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-panes.ts";
import type { ChatPanelSignals } from "./chat-panel-signals.ts";
import { pinChatThread$, unpinChatThread$ } from "./chat-event.ts";
import { setChatThreadArchivedWithFeedback$ } from "./chat-thread-archive.ts";
import {
  changeThreadEmoji$,
  openRenameChatThreadDialogFromThreadMeta$,
} from "./chat-thread-rename.ts";
import { chatThreadsById$ } from "./chat-thread-event-sourcing.ts";
import { CHAT_THREAD_EMOJI_OPTIONS } from "./chat-thread-title.ts";
import { onRef } from "../utils.ts";
import { writeToClipboard } from "../okou-page/clipboard.ts";
import { openChatThreadEmojiMenu$ } from "../okou-page/sidebar-state.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import {
  setupGlobalShortcut,
  type GlobalShortcutBindings,
  type NumberedShortcutBinding,
} from "../../lib/setup-global-shortcut.ts";
import { projectActionShortcutId } from "../../lib/list-shortcut-owner.ts";
import { shortcuts$ } from "../okou-page/settings/user-preferences.ts";
import { rootRecordingEnabled$ } from "../external/feature-switch.ts";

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

interface ChatPageShortcutActions {
  canCopyLink: (event: KeyboardEvent) => boolean;
  canToggleThreadState: (event: KeyboardEvent) => boolean;
  clearEmoji: () => void | Promise<void>;
  openEmojiMenu: () => void | Promise<void>;
  renameThread: (event: KeyboardEvent) => void | Promise<void>;
  scrollBottom: () => void | Promise<void>;
  scrollTop: () => void | Promise<void>;
  setEmoji: (emoji: string) => void | Promise<void>;
  toggleVoiceInput: () => void | Promise<void>;
  canToggleVoiceInput: () => boolean;
  toggleThreadPin: (event: KeyboardEvent) => void | Promise<void>;
  toggleThreadArchive: (event: KeyboardEvent) => void | Promise<void>;
}

interface ChatPageShortcutSetup {
  root: HTMLElement;
  focusedThread: () => ChatPanelSignals | null;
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
    { root, focusedThread }: ChatPageShortcutSetup,
    rootSignal: AbortSignal,
    signal: AbortSignal,
  ) => {
    setupGlobalShortcut(
      createChatPageShortcutBindings({
        canCopyLink: (event) => {
          return (
            get(hasCurrentChatLink$) && isChatPageTarget(root, event.target)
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
            let threadMeta;
            if (thread?.threadId === threadId) {
              threadMeta = get(thread.threadMeta$);
            } else {
              const entity = get(chatThreadsById$).get(threadId);
              threadMeta = entity ? get(entity.meta$) : null;
            }
            await set(
              openRenameChatThreadDialogFromThreadMeta$,
              { threadId, title: threadMeta?.title },
              signal,
            );
          }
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
        canToggleVoiceInput: () => {
          return !get(rootRecordingEnabled$);
        },
        toggleThreadPin: async (event) => {
          if (event.repeat) {
            return;
          }
          const thread = focusedThread();
          const threadId = menuThreadId(event.target) ?? thread?.threadId;
          if (threadId) {
            const entity = get(chatThreadsById$).get(threadId);
            await set(
              entity && get(entity.pinned$) ? unpinChatThread$ : pinChatThread$,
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
            const entity = get(chatThreadsById$).get(threadId);
            await set(
              setChatThreadArchivedWithFeedback$,
              {
                threadId,
                archived: !(entity ? get(entity.meta$).archived : false),
              },
              rootSignal,
            );
          }
        },
      }),
      signal,
      {
        doc: root.ownerDocument,
        shortcuts: () => {
          return get(shortcuts$);
        },
      },
    );
  },
);

function createChatPageShortcutBindings({
  canCopyLink,
  canToggleThreadState,
  clearEmoji,
  openEmojiMenu,
  renameThread,
  scrollBottom,
  scrollTop,
  setEmoji,
  toggleVoiceInput,
  canToggleVoiceInput,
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
    copyLink: {
      allowInEditableTarget: true,
      shouldHandle: canCopyLink,
      run: async () => {
        await writeToClipboard(window.location.href);
      },
    },
    changeIcon: {
      allowInEditableTarget: true,
      run: openEmojiMenu,
    },
    rename: {
      allowInEditableTarget: true,
      shouldHandle: canRenameOrArchiveThread,
      run: renameThread,
    },
    toggleChatPin: {
      allowInEditableTarget: true,
      shouldHandle: canToggleThreadState,
      run: toggleThreadPin,
    },
    toggleArchive: {
      allowInEditableTarget: true,
      shouldHandle: canRenameOrArchiveThread,
      run: toggleThreadArchive,
    },
    voiceInput: {
      allowInEditableTarget: true,
      shouldHandle: canToggleVoiceInput,
      run: toggleVoiceInput,
    },
    scrollTop: {
      allowInEditableTarget: true,
      run: scrollTop,
    },
    scrollBottom: {
      allowInEditableTarget: true,
      run: scrollBottom,
    },
    numbered: [
      {
        action: { group: "threadIcon", digit: 0 },
        allowInEditableTarget: true,
        run: clearEmoji,
      },
      ...CHAT_THREAD_EMOJI_OPTIONS.map(
        (option, index): NumberedShortcutBinding => {
          return {
            action: { group: "threadIcon", digit: index + 1 },
            allowInEditableTarget: true,
            run: () => {
              return setEmoji(option.emoji);
            },
          };
        },
      ),
    ],
  };
}

export function createChatKeyboardScrollRoot(rootSignal: AbortSignal) {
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
      doc.addEventListener("focusin", markActiveThread, { signal });
      doc.addEventListener("pointerdown", markActiveThread, { signal });
      doc.addEventListener("pointerover", markActiveThread, { signal });
      set(
        setupChatPageShortcutActions$,
        {
          root: el,
          focusedThread,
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
