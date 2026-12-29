import { command, computed, state } from "ccstate";
import type { Element } from "hast";

const expanded$ = state<Element | null>(null);
const fullscreen$ = state(false);
export const markdownTableFullscreen$ = computed((get) => {
  return get(fullscreen$);
});
export const toggleMarkdownTableFullscreen$ = command(({ get, set }) => {
  set(fullscreen$, !get(fullscreen$));
});

export const expandedMarkdownTable$ = computed((get) => {
  return get(expanded$);
});

export const setMarkdownTableExpanded$ = command(
  ({ get, set }, table: Element, expanded: boolean, signal: AbortSignal) => {
    if (expanded) {
      signal.throwIfAborted();
      set(fullscreen$, false);
      set(expanded$, table);
      signal.addEventListener(
        "abort",
        () => {
          if (get(expanded$) === table) {
            set(expanded$, null);
          }
        },
        { once: true },
      );
      return;
    }
    if (get(expanded$) === table) {
      set(expanded$, null);
    }
  },
);
