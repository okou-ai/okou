import { command, computed } from "ccstate";
import { desktopWorkspaceMode$ } from "../okou-page/workspace-sidebar-mode.ts";
import { workspaceComposerDraft$ } from "../okou-page/workspace-composer-signals.ts";
import { pageRouter } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import { currentLeftThread$ } from "./chat-thread-pane-state.ts";
import { openMainTab$, type MainPage } from "./main-tabs.ts";

const hasDraft$ = computed((get) => {
  const chat = get(pageRouter.type$) === ROUTES.chat;
  const composer = chat ? get(currentLeftThread$)?.composer : null;
  const draft = chat ? composer?.draft : get(workspaceComposerDraft$);
  return !!(
    (composer && get(composer.editor.hasInput$)) ||
    (draft && "hasInput$" in draft && get(draft.hasInput$)) ||
    (draft &&
      (get(draft.attachments$).length || get(draft.voiceClipIds$).length))
  );
});

// Only a deliberate sidebar visit should keep an unsent page open. A redirect
// after sending a message still replaces the start page in its own slot.
export const openSidebarTab$ = command(
  ({ get, set }, page: MainPage, beside: boolean) => {
    if (!get(desktopWorkspaceMode$) || (!beside && !get(hasDraft$))) {
      return false;
    }
    return set(openMainTab$, page);
  },
);
