import { rememberPanelTab$ } from "./panel-tabs.ts";
import { setupWorkflowDetail$ } from "../workflows-page/workflow-detail-page-setup.ts";
import { workflowPanelId$ } from "../workflows-page/workflows-signals.ts";
import { isPanel } from "../panel-routes.ts";
import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { nodePanel, syncNodePanel$ } from "../remote-node.ts";
import {
  panelCollapsed$,
  panelStartOpen$,
  panelSession$,
} from "./panel-location.ts";
import {
  imageLocation$,
  setupImagePanel$,
  selectGalleryImage$,
} from "./image-panel.ts";
import { libraryArtifactId$ } from "../artifacts-page/artifact-location.ts";
import { artifactCatalogSidebar } from "../artifacts-page/artifact-catalog-instance.ts";
import { setupBrowserPanel$ } from "./browser-panel.ts";
import { command, computed, state } from "ccstate";

import {
  clearToolPanel$,
  hasToolLocation$,
  setupToolPanel$,
} from "./tool-panel.ts";
import { panelRouter, panelSearchParams$ } from "../route.ts";
import { syncGitPanel$, folderKey } from "../projects/project-git.ts";
import { resetQueueQuantity$ } from "../queue-page/queue-panel-state.ts";
import { detach, Reason } from "../utils.ts";
import { createThreadMetaLookup } from "./chat-thread-event-sourcing.ts";
import {
  clearPanelThread$,
  currentRightThread$,
  setupRightThread$,
  setupRightThreadNotFound$,
} from "./chat-thread-panes.ts";
import { setupMailPanel$, selectMailPanel$ } from "./mail-panel.ts";
import { threadMailLocation$ } from "./thread-mail-location.ts";

const resolveRightThreadMeta$ = createThreadMetaLookup();
const setupThreadPanel$ = command(
  async ({ set }, id: string, signal: AbortSignal) => {
    const { meta } = await set(resolveRightThreadMeta$, id, signal);
    signal.throwIfAborted();
    if (meta) {
      await set(setupRightThread$, meta, signal);
    } else {
      await set(setupRightThreadNotFound$, id, signal);
    }
  },
);

const currentPanel$ = computed((get) => {
  const params = get(panelSearchParams$);
  const id = params.get("pnl_type");
  if (!isPanel(id)) {
    return null;
  }
  if (
    (id === "device" || id === "sharedThread") &&
    !get(workspaceModeEnabled$)
  ) {
    return null;
  }
  if (id === "skill" && !get(workflowPanelId$)) {
    return null;
  }
  if (id === "start" && !get(panelStartOpen$)) {
    return null;
  }
  if (id === "image" && !get(imageLocation$)) {
    return null;
  }
  const mail = get(threadMailLocation$);
  if ((id === "mail" || id === "mails" || id === "mail-batch") && !mail) {
    return null;
  }
  const project = id === "project" ? get(nodePanel.project$) : undefined;
  const folder =
    project && project.connectionId && project.path
      ? { connectionId: project.connectionId, path: project.path }
      : null;
  const threadId = params.get("pnl_threadId");
  return { id, kind: get(panelRouter.type$), folder, threadId };
});

const selection$ = state<string | null>(null);
export const stopPanel$ = command(({ set }) => {
  set(panelRouter.stop$);
  set(selection$, null);
  set(clearPanelThread$);
  set(clearToolPanel$);
});
const setupPanel$ = command(
  async ({ get, set }, changed: boolean, signal: AbortSignal) => {
    const panel = get(currentPanel$);
    if (!panel) {
      return;
    }
    const { kind, threadId, folder } = panel;
    if (kind !== "chat" || get(currentRightThread$)?.threadId !== threadId) {
      set(clearPanelThread$);
    }
    if (!get(hasToolLocation$)) {
      set(clearToolPanel$);
    }
    if (kind === "node") {
      await Promise.all([
        changed && set(nodePanel.setup$, signal),
        set(syncGitPanel$, folder, signal),
      ]);
      signal.throwIfAborted();
      return;
    }
    if (kind === "image") {
      await set(setupImagePanel$, signal);
      return;
    }
    if (kind === "browser" && typeof threadId === "string") {
      set(setupBrowserPanel$, threadId, signal);
    }
    if (get(hasToolLocation$)) {
      await set(setupToolPanel$, signal);
      return;
    }
    if (kind === "skill") {
      await set(setupWorkflowDetail$, signal);
      return;
    }
    if (kind === "queue") {
      set(resetQueueQuantity$);
    }
    if (get(threadMailLocation$)) {
      set(setupMailPanel$, signal);
      if (kind !== "mails") {
        await set(selectMailPanel$, false, signal);
      }
      return;
    }
    if (get(libraryArtifactId$)) {
      await set(artifactCatalogSidebar.openArtifact$, signal);
      return;
    }
    if (kind === "chat" && threadId) {
      await set(setupThreadPanel$, threadId, signal);
    }
  },
);

// A history navigation can also hide a desktop with active input.
const releaseHiddenDesktop$ = command(({ get, set }) => {
  const { desktop } = nodePanel;
  if (get(desktop.phase$) === "controlling") {
    set(desktop.toggle$);
  }
});

const agentSelection$ = computed((get) => {
  return (
    get(panelSearchParams$).get("pnl_agentRef") ??
    get(panelSearchParams$).get("pnl_agentSession")
  );
});
const panelSelection$ = computed((get) => {
  const panel = get(currentPanel$);
  if (panel?.folder) {
    return folderKey(panel.folder);
  }
  if (panel?.id === "agent") {
    return JSON.stringify(get(agentSelection$));
  }
  if (panel?.id === "image") {
    return JSON.stringify(get(imageLocation$)?.imageId);
  }
  return JSON.stringify(get(threadMailLocation$));
});
export const syncPanel$ = command(({ get, set }, parent: AbortSignal) => {
  if (parent.aborted) {
    return;
  }
  const panel = get(currentPanel$);
  const previous = get(panelSession$);
  if (!panel) {
    if (previous) {
      set(stopPanel$);
    }
    return;
  }
  const { id } = panel;
  if (get(panelCollapsed$)) {
    set(releaseHiddenDesktop$);
  }
  const { changed, signal } = set(panelRouter.setup$, parent);
  const previousSelection = get(selection$);
  const selection = get(panelSelection$);
  if (panel.kind === "node") {
    set(syncNodePanel$, changed || previousSelection !== selection, signal);
  }
  if (!changed && previousSelection === selection) {
    // Revealing a retained chat does not produce a new batch of events.
    const thread = get(currentRightThread$);
    if (thread && !get(panelCollapsed$)) {
      detach(set(thread.markThreadReadIfNeeded$, signal), Reason.Daemon);
    }
    return;
  }
  set(selection$, selection);
  if (changed) {
    const libraryId = get(libraryArtifactId$);
    signal.addEventListener(
      "abort",
      () => {
        if (set(panelRouter.readSignal$) !== signal) {
          return;
        }

        if (libraryId) {
          // The panel is already aborting. Its workspace owns the reveal.
          set(artifactCatalogSidebar.close$, parent);
        }
      },
      { once: true },
    );
  }
  if (changed || panel.kind === "node") {
    // Route delivery is synchronous. Each panel owns its setup until navigation.
    detach(set(setupPanel$, changed, signal), Reason.Daemon);
    if (changed) {
      set(rememberPanelTab$);
    }
  } else if (id === "image") {
    detach(set(selectGalleryImage$, signal), Reason.Daemon);
  } else if (id === "mail" || id === "mail-batch") {
    detach(set(selectMailPanel$, true, signal), Reason.Daemon);
  }
});
