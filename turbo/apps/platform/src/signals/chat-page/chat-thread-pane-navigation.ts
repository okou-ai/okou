import { command } from "ccstate";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { detachedNavigateTo$, searchParams$, hash$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";

import { panelParams, sideChatId, withoutPanel } from "./panel-location.ts";

export const loadLeftThread$ = command(
  ({ get, set }, threadId: string): void => {
    if (get(currentChatThreadId$) === threadId) {
      return;
    }

    const params = get(searchParams$);
    const side = sideChatId(params);
    const next =
      side && side !== threadId
        ? new URLSearchParams(params)
        : withoutPanel(params);
    set(detachedNavigateTo$, ROUTES.chat, {
      pathParams: { threadId },
      searchParams: next,
    });
  },
);

export const loadRightThread$ = command(
  ({ get, set }, threadId: string): void => {
    const mainThreadId = get(currentChatThreadId$);
    if (!mainThreadId || mainThreadId === threadId) {
      return;
    }

    if (sideChatId(get(searchParams$)) === threadId) {
      return;
    }

    const next = panelParams(get(searchParams$), { panel: "chat", threadId });
    set(detachedNavigateTo$, ROUTES.chat, {
      pathParams: { threadId: mainThreadId },
      hash: get(hash$),
      searchParams: next,
    });
  },
);
