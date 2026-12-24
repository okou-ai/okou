import { command } from "ccstate";
import { chatThreadMetaMap$ } from "./chat-thread-event-sourcing.ts";
import {
  applyChatThreadEmoji,
  removeChatThreadEmoji,
} from "./chat-thread-title.ts";
import {
  openRenameChatThreadDialog$,
  closeRenameChatThreadDialog$,
  renameDialogInput$,
  renameDialogThreadId$,
  closeChatThreadEmojiMenu$,
  emojiMenu$,
} from "../okou-page/sidebar-state.ts";
import { renameChatThread$ } from "./chat-event.ts";
import { pendingChatThreadActions$ } from "./chat-thread-submission.ts";

export interface RenameChatThreadDialogRequest {
  readonly threadId: string;
  readonly title?: string | null;
}

/**
 * Saves a title typed into the Rename dialog or the sidebar's in-place field.
 * Both read it the same way: surrounding space is not part of a title, and an
 * empty or unchanged one leaves the chat as it is.
 */
export const renameChatThreadFromInput$ = command(
  async (
    { get, set },
    { threadId, input }: { threadId: string; input: string },
    signal: AbortSignal,
  ) => {
    const title = input.trim();
    const currentTitle = get(chatThreadMetaMap$).get(threadId)?.title?.trim();
    if (!title || title === currentTitle) {
      return;
    }
    await set(renameChatThread$, { threadId, title }, signal);
  },
);

export const openRenameChatThreadDialogFromThreadMeta$ = command(
  (
    { get, set },
    request: RenameChatThreadDialogRequest,
    _signal: AbortSignal,
  ) => {
    if (get(pendingChatThreadActions$).has(request.threadId)) {
      return;
    }
    set(openRenameChatThreadDialog$, {
      threadId: request.threadId,
      title: request.title,
    });
  },
);

export const openRenameChatThreadDialogForThreadId$ = command(
  ({ get, set }, threadId: string, signal: AbortSignal) => {
    const meta = get(chatThreadMetaMap$).get(threadId) ?? null;
    set(
      openRenameChatThreadDialogFromThreadMeta$,
      {
        threadId,
        title: meta?.title,
      },
      signal,
    );
  },
);

export const submitThreadRename$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const threadId = get(renameDialogThreadId$);
    const input = get(renameDialogInput$);
    if (!threadId || !input.trim()) {
      return;
    }
    set(closeRenameChatThreadDialog$);
    return set(renameChatThreadFromInput$, { threadId, input }, signal);
  },
);

export const changeThreadEmoji$ = command(
  async (
    { get, set },
    threadId: string,
    emoji: string | null,
    signal: AbortSignal,
  ) => {
    const current = get(chatThreadMetaMap$).get(threadId);
    const menu = get(emojiMenu$);
    const title = current
      ? current.title
      : menu?.threadId === threadId
        ? menu.title
        : null;
    const next =
      emoji === null
        ? removeChatThreadEmoji(title)
        : applyChatThreadEmoji(title, emoji);
    if (next && next !== title) {
      await set(renameChatThread$, { threadId, title: next }, signal);
      signal.throwIfAborted();
    }
    if (menu?.threadId === threadId && get(emojiMenu$) === menu) {
      set(closeChatThreadEmojiMenu$);
    }
  },
);
