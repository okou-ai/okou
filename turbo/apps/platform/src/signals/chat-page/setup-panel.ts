import { desktopWorkspaceMode$ } from "../okou-page/workspace-sidebar-mode.ts";
import { nodePanel, syncNodePanel$ } from "../remote-node.ts";
import {
  panelCollapsed$,
  panelOwnerKeys,
  panelStartOpen$,
  isPanel,
  panelSession$,
  setPanelSession$,
} from "./panel-location.ts";
import {
  imageLocation$,
  setupImagePanel$,
  selectGalleryImage$,
} from "./image-panel.ts";
import { libraryArtifactId$ } from "../artifacts-page/artifact-location.ts";
import { artifactCatalogSidebar } from "../artifacts-page/artifact-catalog-instance.ts";
import { setupBrowserPanel$ } from "./browser-panel.ts";
import { command, computed } from "ccstate";
import { authenticatedSessionKey$ } from "../auth.ts";
import {
  clearToolPanel$,
  hasToolLocation$,
  setupToolPanel$,
} from "./tool-panel.ts";
import { panelSearchParams$ } from "../route.ts";
import { projects$ } from "../projects/projects.ts";
import {
  gitProjectId$,
  setupGitPanel$,
  folderKey,
} from "../projects/project-git.ts";
import { resetQueueQuantity$ } from "../queue-page/queue-panel-state.ts";
import { detach, Reason, resetSignal } from "../utils.ts";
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

function panelKind(id: keyof typeof panelOwnerKeys) {
  return id === "dashboard" ||
    id === "desktop" ||
    id === "terminal" ||
    id === "agent"
    ? "node"
    : id;
}

const currentPanel$ = computed((get) => {
  const params = get(panelSearchParams$);
  const id = params.get("pnl_type");
  if (!isPanel(id)) {
    return null;
  }
  if (
    (id === "connector" || id === "device" || id === "sharedThread") &&
    !get(desktopWorkspaceMode$)
  ) {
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
  const projectId = id === "local" ? get(gitProjectId$) : null;
  const project =
    projectId &&
    get(projects$).find((p) => {
      return p.id === projectId;
    });
  const folder =
    project && project.connectionId && project.path
      ? { connectionId: project.connectionId, path: project.path }
      : null;
  const threadId = params.get("pnl_threadId");
  const kind = panelKind(id);
  const key = JSON.stringify([
    get(authenticatedSessionKey$),
    kind,
    ...panelOwnerKeys[id].map((name) => {
      return params.get("pnl_" + name);
    }),
    folder && folderKey(folder),
  ]);
  return { id, kind, key, folder, threadId };
});

const resetPanelSignal$ = resetSignal();
export const stopPanel$ = command(({ get, set }) => {
  if (get(panelSession$)) {
    set(resetPanelSignal$);
  }
  set(clearPanelThread$);
  set(clearToolPanel$);
});
const setupPanel$ = command(async ({ get, set }, signal: AbortSignal) => {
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
    await set(nodePanel.setup$, signal);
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
  if (kind === "local" && folder) {
    await set(setupGitPanel$, folder, signal);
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
});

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
  const { key, id } = panel;
  if (get(panelCollapsed$)) {
    set(releaseHiddenDesktop$);
  }
  const changed = previous?.key !== key;
  const signal = changed ? set(resetPanelSignal$, parent) : previous.signal;
  const selection = JSON.stringify(
    id === "agent"
      ? get(agentSelection$)
      : id === "image"
        ? get(imageLocation$)?.imageId
        : get(threadMailLocation$),
  );
  if (panel.kind === "node") {
    set(syncNodePanel$, previous?.selection !== selection, signal);
  }
  if (!changed && previous.selection === selection) {
    // Revealing a retained chat does not produce a new batch of events.
    const thread = get(currentRightThread$);
    if (thread && !get(panelCollapsed$)) {
      detach(
        set(thread.markThreadReadIfNeeded$, previous.signal),
        Reason.Daemon,
      );
    }
    return;
  }
  set(setPanelSession$, { key, signal, selection });
  if (changed) {
    const libraryId = get(libraryArtifactId$);
    signal.addEventListener(
      "abort",
      () => {
        if (get(panelSession$)?.signal !== signal) {
          return;
        }
        set(setPanelSession$, null);
        if (libraryId) {
          // The panel is already aborting. Its workspace owns the reveal.
          set(artifactCatalogSidebar.close$, parent);
        }
      },
      { once: true },
    );
    // Route delivery is synchronous. Each panel owns its setup until navigation.
    detach(set(setupPanel$, signal), Reason.Daemon);
  } else if (id === "image") {
    detach(set(selectGalleryImage$, signal), Reason.Daemon);
  } else if (id === "mail" || id === "mail-batch") {
    detach(set(selectMailPanel$, true, signal), Reason.Daemon);
  }
});
