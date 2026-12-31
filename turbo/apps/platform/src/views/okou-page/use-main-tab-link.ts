import { useSet } from "ccstate-react";
import type { MouseEvent } from "react";
import type { MainPage } from "../../signals/chat-page/main-tabs.ts";
import { openSidebarTab$ } from "../../signals/chat-page/main-tab-link.ts";

export function useMainTabLink(page: MainPage) {
  const open = useSet(openSidebarTab$);
  return (event: MouseEvent<HTMLAnchorElement>) => {
    if (
      event.defaultPrevented ||
      event.shiftKey ||
      event.altKey ||
      event.button > 1
    ) {
      return;
    }
    if (open(page, event.metaKey || event.ctrlKey || event.button === 1)) {
      event.preventDefault();
    }
  };
}
