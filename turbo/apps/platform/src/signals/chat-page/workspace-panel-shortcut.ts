import { command, computed } from "ccstate";
import { artifactCatalogSidebar } from "../artifacts-page/artifact-catalog-instance.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { mobileChatViewport$ } from "../okou-page/pwa-navigation.ts";
import { directoryPanel$ } from "../okou-page/workspace-directory.ts";
import { toggleDirectoryFullscreen$ } from "../okou-page/workspace-directory-panel.ts";
import { queuePanelOpen$ } from "../queue-page/queue-panel-state.ts";
import { remotePanel$ } from "../remote-node.ts";
import { sidebarViewport } from "../remote-viewport.ts";
import { panelRouteParams$, updatePanelSearchParams$ } from "../route.ts";
import {
  prepareNarrowPanelScroll$,
  restoreNarrowPanelScroll$,
} from "./chat-layout.ts";
import { imageLocation$, toggleImageFullscreen$ } from "./image-panel.ts";
import { mailListPanel$, mailPanelTarget$ } from "./mail-panel.ts";
import {
  expandWorkspacePanel$,
  openThreadArtifacts$,
} from "./panel-coordinator.ts";
import {
  panelCollapsed$,
  panelSession$,
  sideChatId$,
  workspacePanelAvailable$,
} from "./panel-location.ts";
import { activatePanelTab$, panelTabs$ } from "./panel-tabs.ts";
import { toolPanel$ } from "./tool-panel.ts";
import { refreshWorkspaceLayout$ } from "./workspace-layout.ts";

export const canToggleWorkspacePanel$ = computed((get) => {
  return (
    !get(mobileChatViewport$) &&
    Boolean(
      get(panelSession$) ||
      get(currentChatThreadId$) ||
      get(workspacePanelAvailable$),
    )
  );
});

const panelExpanded$ = computed((get) => {
  return !!get(panelSession$) && !get(panelCollapsed$);
});

export const chatPanelToggle$ = computed((get) => {
  if (!get(workspacePanelAvailable$) || get(mobileChatViewport$)) {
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
      if (get(workspacePanelAvailable$)) {
        const snapshot = get(panelTabs$);
        const { recent } = await snapshot;
        signal.throwIfAborted();
        if (get(panelTabs$) !== snapshot || get(panelSession$)) {
          return;
        }
        const target = recent[0];
        if (!target) {
          return;
        }
        set(prepareNarrowPanelScroll$);
        set(activatePanelTab$, target);
        await set(refreshWorkspaceLayout$, signal);
        return;
      }
      set(prepareNarrowPanelScroll$);
      set(openThreadArtifacts$, get(currentChatThreadId$));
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

type PanelFullscreenOwner = "image" | "directory" | "catalog" | "tool" | "node";

const panelFullscreenOwner$ = computed((get): PanelFullscreenOwner | null => {
  if (get(mobileChatViewport$) || get(panelCollapsed$)) {
    return null;
  }
  if (get(imageLocation$)) {
    return "image";
  }
  if (get(directoryPanel$)) {
    return "directory";
  }
  if (get(artifactCatalogSidebar.open$)) {
    return "catalog";
  }
  if (get(mailListPanel$)) {
    return null;
  }
  const tools = get(toolPanel$);
  const target = tools ? get(tools.panel.target$) : null;
  if (tools && target) {
    return target.type === "artifacts" ||
      target.type === "artifact" ||
      target.type === "browser"
      ? "tool"
      : null;
  }
  if (get(mailPanelTarget$) || get(queuePanelOpen$) || get(sideChatId$)) {
    return null;
  }
  return get(remotePanel$) ? "node" : null;
});

export function hasPanelFullscreenControl(): boolean {
  return (
    document
      .querySelector(
        '[data-sidebar-layout-owner="panel"] [data-slot="panel-fullscreen"]',
      )
      ?.checkVisibility() ?? false
  );
}

export const canToggleWorkspacePanelFullscreen$ = computed((get) => {
  return get(panelFullscreenOwner$) !== null;
});

export const toggleWorkspacePanelFullscreen$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const owner = get(panelFullscreenOwner$);
    if (!owner || !hasPanelFullscreenControl()) {
      return;
    }
    switch (owner) {
      case "image": {
        set(toggleImageFullscreen$);
        return;
      }
      case "directory": {
        await set(toggleDirectoryFullscreen$, signal);
        return;
      }
      case "catalog": {
        await set(artifactCatalogSidebar.toggleFullscreen$, signal);
        return;
      }
      case "tool": {
        const tools = get(toolPanel$);
        if (tools) {
          await set(tools.panel.toggleFullscreen$, signal);
        }
        return;
      }
      case "node": {
        set(sidebarViewport.toggle$, signal);
        return;
      }
    }
  },
);
