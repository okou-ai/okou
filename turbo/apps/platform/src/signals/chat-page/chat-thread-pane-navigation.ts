import { command, computed } from "ccstate";
import { mobileChatViewport$ } from "../okou-page/pwa-navigation.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { detachedNavigateTo$, updatePanelParams$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";

import {
  panelGuideAvailable$,
  panelParams,
  sideChatId$,
} from "./panel-location.ts";

export const loadLeftThread$ = command(
  ({ get, set }, threadId: string): void => {
    if (get(currentChatThreadId$) === threadId) {
      return;
    }

    set(detachedNavigateTo$, ROUTES.chat, {
      pathParams: { threadId },
    });
  },
);

export const canOpenSideChat$ = computed((get) => {
  return (
    Boolean(get(currentChatThreadId$)) ||
    (get(panelGuideAvailable$) && !get(mobileChatViewport$))
  );
});

export const loadRightThread$ = command(
  ({ get, set }, threadId: string): void => {
    if (!get(canOpenSideChat$) || get(currentChatThreadId$) === threadId) {
      return;
    }

    if (get(sideChatId$) === threadId) {
      return;
    }

    set(updatePanelParams$, panelParams({ type: "chat", threadId }));
  },
);
