import { command, computed, state } from "ccstate";
import type { createChatKeyboardScrollRoot } from "./chat-keyboard.ts";
import type { createSidebarChatThreadLayoutRef } from "./chat-list-layout.ts";
import type { createChatListNavigation } from "./chat-list-navigation.ts";
import type { createSidebarChatThreadItemSignalsRegistry } from "./sidebar-chat-thread-item.ts";

interface ChatListBindings {
  readonly navigate$: ReturnType<typeof createChatListNavigation>;
  readonly keyboardRoot$: ReturnType<typeof createChatKeyboardScrollRoot>;
  readonly layoutRef$: ReturnType<typeof createSidebarChatThreadLayoutRef>;
  readonly items: ReturnType<typeof createSidebarChatThreadItemSignalsRegistry>;
  readonly recentItems: ReturnType<
    typeof createSidebarChatThreadItemSignalsRegistry
  >;
}

const bindings$ = state<ChatListBindings | null>(null);

export const installChatListBindings$ = command(
  ({ set }, bindings: ChatListBindings) => {
    set(bindings$, bindings);
  },
);

export const chatListBindings$ = computed((get) => {
  const bindings = get(bindings$);
  if (!bindings) {
    throw new Error("Chat list requires application setup");
  }
  return bindings;
});
