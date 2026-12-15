import { command } from "ccstate";
import { chatThreadMetaMap$ } from "./chat-thread-event-sourcing.ts";
import { openRenameChatThreadDialog$ } from "../okou-page/sidebar-state.ts";
import { renameChatThread$ } from "./chat-event.ts";
import {
  applyChatThreadEmoji,
  removeChatThreadEmoji,
} from "./chat-thread-title.ts";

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
  ({ set }, request: RenameChatThreadDialogRequest, _signal: AbortSignal) => {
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

export const setChatThreadEmojiFromThreadMeta$ = command(
  async (
    { get, set },
    { threadId, emoji }: { threadId: string; emoji: string },
    signal: AbortSignal,
  ) => {
    const meta = get(chatThreadMetaMap$).get(threadId) ?? null;
    await set(
      renameChatThread$,
      {
        threadId,
        title: applyChatThreadEmoji(meta?.title, emoji),
      },
      signal,
    );
  },
);

export const clearChatThreadEmojiFromThreadMeta$ = command(
  async (
    { get, set },
    { threadId }: { threadId: string },
    signal: AbortSignal,
  ) => {
    const meta = get(chatThreadMetaMap$).get(threadId) ?? null;
    const nextTitle = removeChatThreadEmoji(meta?.title);
    if (!nextTitle) {
      return;
    }
    await set(renameChatThread$, { threadId, title: nextTitle }, signal);
  },
);
