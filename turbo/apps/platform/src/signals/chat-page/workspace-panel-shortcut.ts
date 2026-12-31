import { command, computed } from "ccstate";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { mobileChatViewport$ } from "../okou-page/pwa-navigation.ts";
import { desktopWorkspaceMode$ } from "../okou-page/workspace-sidebar-mode.ts";
import {
  panelRouteParams$,
  updatePanelSearchParams$,
  navigatePanel$,
} from "../route.ts";
import {
  prepareNarrowPanelScroll$,
  restoreNarrowPanelScroll$,
} from "./chat-layout.ts";
import {
  expandWorkspacePanel$,
  openThreadArtifacts$,
} from "./panel-coordinator.ts";
import {
  panelCollapsed$,
  panelGuideAvailable$,
  panelParams,
  panelSession$,
} from "./panel-location.ts";
import { refreshWorkspaceLayout$ } from "./workspace-layout.ts";

export const canToggleWorkspacePanel$ = computed((get) => {
  return (
    !get(mobileChatViewport$) &&
    Boolean(
      get(panelSession$) ||
      get(currentChatThreadId$) ||
      get(panelGuideAvailable$),
    )
  );
});

const panelExpanded$ = computed((get) => {
  return !!get(panelSession$) && !get(panelCollapsed$);
});

export const canTogglePanelPin$ = computed((get) => {
  return get(desktopWorkspaceMode$) && get(panelExpanded$);
});

export const chatPanelToggle$ = computed((get) => {
  if (!get(panelGuideAvailable$) || get(mobileChatViewport$)) {
    return null;
  }
  return get(panelExpanded$) ? "hide" : "show";
});

export const toggleWorkspacePanel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(canToggleWorkspacePanel$)) {
      return;
    }
    if (!get(panelSession$)) {
      set(prepareNarrowPanelScroll$);
      if (get(panelGuideAvailable$)) {
        set(navigatePanel$, panelParams({ type: "start" }));
      } else {
        set(openThreadArtifacts$, get(currentChatThreadId$));
      }
      return;
    }
    if (get(panelCollapsed$)) {
      set(expandWorkspacePanel$);
    } else {
      const params = new URLSearchParams(get(panelRouteParams$));
      params.set("pnl_collapsed", "1");
      set(updatePanelSearchParams$, params);
      await set(restoreNarrowPanelScroll$, signal);
    }
    await set(refreshWorkspaceLayout$, signal);
  },
);
