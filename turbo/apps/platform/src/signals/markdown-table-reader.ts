import { command, computed, state } from "ccstate";
import type { Element } from "hast";

const expanded$ = state<Element | null>(null);

export const expandedMarkdownTable$ = computed((get) => {
  return get(expanded$);
});

export const setMarkdownTableExpanded$ = command(
  ({ get, set }, table: Element, expanded: boolean, signal: AbortSignal) => {
    if (expanded) {
      signal.throwIfAborted();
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
