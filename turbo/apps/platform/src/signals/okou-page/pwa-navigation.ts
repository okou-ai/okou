import { command, computed, state } from "ccstate";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "../../views/okou-page/sidebar-breakpoint.ts";

const mobileViewport$ = state(false);
// 240px sidebar + 420px chat + 400px panel, plus the sheet frame and seam.
const roomForSidebar$ = state(true);
export const compactWorkspace$ = computed((get) => {
  return !get(roomForSidebar$);
});
const composeRequested$ = state(false);

export const mobileChatViewport$ = computed((get) => {
  return get(mobileViewport$);
});

export const pwaChatListVisible$ = computed((get) => {
  return get(mobileViewport$) && !get(composeRequested$);
});

// Prompt links open their prepared composer. The chat home
// URL is the list; starting a new chat opens its existing thread route.
export function isPwaComposeRequested(searchParams: URLSearchParams): boolean {
  return Boolean(
    searchParams.get("prompt") || searchParams.get("compose") === "1",
  );
}

export const setPwaComposeRequested$ = command(
  ({ set }, requested: boolean) => {
    set(composeRequested$, requested);
  },
);

export const setupPwaNavigation$ = command(({ set }, signal: AbortSignal) => {
  const desktop = window.matchMedia(SIDEBAR_DESKTOP_MEDIA_QUERY);
  const wide = window.matchMedia("(min-width: 1079px)");
  const update = () => {
    set(roomForSidebar$, wide.matches);
    set(mobileViewport$, !desktop.matches);
  };
  update();
  desktop.addEventListener("change", update, { signal });
  wide.addEventListener("change", update, { signal });
});
