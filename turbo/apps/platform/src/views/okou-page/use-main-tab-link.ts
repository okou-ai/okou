import { useSet } from "ccstate-react";
import type { MouseEvent } from "react";
import { shortcutPlatform } from "../../lib/global-keyboard-shortcuts.ts";
import {
  openMainTab$,
  type MainPage,
} from "../../signals/chat-page/main-tabs.ts";

export function useMainTabLink(page: MainPage) {
  const open = useSet(openMainTab$);
  return (event: MouseEvent<HTMLAnchorElement>) => {
    if (
      event.defaultPrevented ||
      event.button !== 0 ||
      event.shiftKey ||
      event.altKey
    ) {
      return;
    }
    const modified =
      shortcutPlatform() === "mac" ? event.metaKey : event.ctrlKey;
    if (modified && open(page)) {
      event.preventDefault();
    }
  };
}
