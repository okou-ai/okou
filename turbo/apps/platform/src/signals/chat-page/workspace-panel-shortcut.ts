import { command, computed } from "ccstate";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { workspacePanelToggleEnabled$ } from "../external/feature-switch.ts";
import { mobileChatViewport$ } from "../okou-page/pwa-navigation.ts";
import {
  panelSearchParams$,
  replacePanelParams$,
  updatePanelParams$,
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
  panelParams,
  panelSession$,
} from "./panel-location.ts";
import { refreshWorkspaceLayout$ } from "./workspace-layout.ts";

export const canToggleWorkspacePanel$ = computed((get) => {
  return (
    !get(mobileChatViewport$) &&
    Boolean(get(panelSession$) || get(currentChatThreadId$))
  );
});

// Only a desktop chat has a header where the user can restore the panel.
export const chatPanelToggle$ = computed((get) => {
  if (
    !get(workspacePanelToggleEnabled$) ||
    !get(currentChatThreadId$) ||
    !get(canToggleWorkspacePanel$)
  ) {
    return null;
  }
  return get(panelSession$) && !get(panelCollapsed$) ? "hide" : "show";
});

export const toggleWorkspacePanel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(canToggleWorkspacePanel$)) {
      return;
    }
    if (!get(panelSession$)) {
      const threadId = get(currentChatThreadId$);
      if (threadId) {
        set(prepareNarrowPanelScroll$);
        if (get(workspacePanelToggleEnabled$)) {
          set(updatePanelParams$, panelParams({ type: "start" }));
        } else {
          set(openThreadArtifacts$, threadId);
        }
      }
      return;
    }
    if (get(panelCollapsed$)) {
      set(expandWorkspacePanel$);
    } else {
      const params = new URLSearchParams(get(panelSearchParams$));
      params.set("pnl_collapsed", "1");
      set(replacePanelParams$, params);
      await set(restoreNarrowPanelScroll$, signal);
    }
    await set(refreshWorkspaceLayout$, signal);
  },
);
