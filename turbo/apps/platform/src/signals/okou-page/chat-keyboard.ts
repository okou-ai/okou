import { command } from "ccstate";
import { workspaceChatComposerSignals$ } from "./workspace-composer-signals.ts";
import { shortcuts$ } from "./settings/user-preferences.ts";
import { setupGlobalShortcut } from "../../lib/setup-global-shortcut.ts";
import {
  FOR_YOU_ENTRY_KEY,
  NEW_CHAT_ENTRY_KEY,
} from "../chat-page/chat-list-navigation.ts";
import { chatListBindings$ } from "../chat-page/chat-list-bindings.ts";
import { projectRowKey } from "../chat-page/chat-thread-list-rows.ts";

/**
 * Moves a main-pane page to its neighbours in the chat list. `currentKey` is
 * the page's own entry or Project key. A page outside the list has nothing
 * above it, so it leaves the upward keys to the focused control and only
 * enters the list downward.
 */
const setupChatListNavigationShortcuts$ = command(
  ({ get, set }, currentKey: string | null, signal: AbortSignal) => {
    const { navigate$ } = get(chatListBindings$);
    function navigate(direction: "prev" | "next") {
      return set(
        navigate$,
        { currentKey, direction, pane: "main", excludedThreadId: null },
        signal,
      );
    }
    setupGlobalShortcut(
      {
        previousThread: {
          allowInEditableTarget: true,
          shouldHandle: () => {
            return currentKey !== null;
          },
          run: () => {
            return navigate("prev");
          },
        },
        nextThread: {
          allowInEditableTarget: true,
          run: () => {
            return navigate("next");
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

const setupVoiceShortcut$ = command(({ get, set }, signal: AbortSignal) => {
  setupGlobalShortcut(
    {
      voiceInput: {
        allowInEditableTarget: true,
        run: () => {
          set(get(workspaceChatComposerSignals$).voice.toggle$);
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
});

export const setupChatKeyboardShortcuts$ = command(
  ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(setupVoiceShortcut$, signal);
    set(setupChatListNavigationShortcuts$, NEW_CHAT_ENTRY_KEY, signal);
  },
);

export const setupProjectPageKeyboardShortcuts$ = command(
  ({ set }, projectId: string, signal: AbortSignal) => {
    set(setupVoiceShortcut$, signal);
    // A Project page is the Project's own position in the chat list.
    set(setupChatListNavigationShortcuts$, projectRowKey(projectId), signal);
  },
);

export const setupForYouPageKeyboardShortcuts$ = command(
  ({ set }, signal: AbortSignal) => {
    set(setupChatListNavigationShortcuts$, FOR_YOU_ENTRY_KEY, signal);
  },
);
