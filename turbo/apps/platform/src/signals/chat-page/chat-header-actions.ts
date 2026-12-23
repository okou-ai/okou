import { sideChatId$ } from "./panel-location.ts";
import { computed } from "ccstate";

import { currentChatThreadId$ } from "../chat-thread-list.ts";

/** The chat the route asks the secondary pane to show, if any. */
export const secondaryHeaderThreadId$ = computed((get) => {
  const primary = get(currentChatThreadId$);
  const secondary = get(sideChatId$);
  return primary === null || secondary === primary ? null : secondary;
});
