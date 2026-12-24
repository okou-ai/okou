import { command, computed, state } from "ccstate";
import type { Element } from "hast";
import { pageVersion$ } from "./page-signal.ts";

// Page-scoped like the table connection: navigation closes an expanded table.
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return
const pageExpandedTable$ = computed((get) => {
  get(pageVersion$);
  return state<Element | null>(null);
});

export const expandedMarkdownTable$ = computed((get) => {
  return get(get(pageExpandedTable$));
});

export const setMarkdownTableExpanded$ = command(
  ({ get, set }, table: Element, expanded: boolean) => {
    const expanded$ = get(pageExpandedTable$);
    if (expanded) {
      set(expanded$, table);
      return;
    }
    if (get(expanded$) === table) {
      set(expanded$, null);
    }
  },
);
