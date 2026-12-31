import { command, computed, state, type Command } from "ccstate";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "../../views/okou-page/sidebar-breakpoint.ts";

const mobileViewport$ = state(false);
const composeRequested$ = state(false);

export const mobileChatViewport$ = computed((get) => {
  return get(mobileViewport$);
});

export const homeDirectory$ = computed((get) => {
  return !get(composeRequested$);
});

export const pwaChatListVisible$ = computed((get) => {
  return get(mobileViewport$) && get(homeDirectory$);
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

export const setupPwaNavigation$ = command(
  ({ set }, signal: AbortSignal, enterDesktop$: Command<void, []>) => {
    const desktop = window.matchMedia(SIDEBAR_DESKTOP_MEDIA_QUERY);
    set(mobileViewport$, !desktop.matches);
    desktop.addEventListener(
      "change",
      () => {
        set(mobileViewport$, !desktop.matches);
        if (desktop.matches) {
          set(enterDesktop$);
        }
      },
      { signal },
    );
  },
);
