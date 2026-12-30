import { command } from "ccstate";
import { hasOpenDialog } from "../../lib/has-open-dialog.ts";
import { currentChatThreadListIds$ } from "../chat-thread-list.ts";
import { currentLeftThread$ } from "../chat-page/chat-thread-panes.ts";
import { loadLeftThread$ } from "../chat-page/chat-thread-pane-navigation.ts";
import { onDomEventFn, onRef } from "../utils.ts";
import { navigateToChat$ } from "./nav.ts";
import { threadNumberShortcutIndex$ } from "./thread-number-shortcuts.ts";

export const setThreadListNumberShortcutRoot$ = onRef(
  command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
    const doc = element.ownerDocument;
    doc.addEventListener(
      "keydown",
      onDomEventFn(async (event: KeyboardEvent) => {
        const index = set(threadNumberShortcutIndex$, event);
        if (
          index === undefined ||
          hasOpenDialog(doc) ||
          doc.querySelector('[role="menu"]')
        ) {
          return;
        }
        event.preventDefault();
        const threadIds = get(currentChatThreadListIds$);
        const threadId = (await threadIds)[index];
        signal.throwIfAborted();
        if (!threadId || get(currentChatThreadListIds$) !== threadIds) {
          return;
        }
        if (get(currentLeftThread$)) {
          set(loadLeftThread$, threadId);
        } else {
          set(navigateToChat$, threadId);
        }
      }),
      { signal },
    );
  }),
);
