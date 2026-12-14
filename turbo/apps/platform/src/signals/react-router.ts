import { command, computed, state } from "ccstate";
import type { ReactNode } from "react";

// The app rail stays mounted across all three workspace layouts. Plain pages
// get a default frame, chat pages share their list, and pages with their own
// panels compose PageLayout directly.
type PageLayout = "sidebar" | "chat" | "custom" | "standalone" | "none";

const internalLayout$ = state<PageLayout>("none");
const internalPage$ = state<ReactNode | undefined>(undefined);

export const pageLayout$ = computed((get) => {
  return get(internalLayout$);
});

export const page$ = computed((get) => {
  return get(internalPage$);
});

export const updatePage$ = command(
  ({ set }, page: ReactNode, layout: PageLayout = "none") => {
    set(internalLayout$, layout);
    set(internalPage$, page);
  },
);
