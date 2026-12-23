import { command } from "ccstate";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { detachedNavigateTo$, updatePanelParams$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";

import { panelParams, sideChatId$ } from "./panel-location.ts";

export const loadLeftThread$ = command(
  ({ get, set }, threadId: string): void => {
    if (get(currentChatThreadId$) === threadId) {
      return;
    }

    set(detachedNavigateTo$, ROUTES.chat, {
      pathParams: { threadId },
      panel: get(sideChatId$) === threadId ? new URLSearchParams() : undefined,
    });
  },
);

export const loadRightThread$ = command(
  ({ get, set }, threadId: string): void => {
    const mainThreadId = get(currentChatThreadId$);
    if (!mainThreadId || mainThreadId === threadId) {
      return;
    }

    if (get(sideChatId$) === threadId) {
      return;
    }

    set(updatePanelParams$, panelParams({ type: "chat", threadId }));
  },
);
