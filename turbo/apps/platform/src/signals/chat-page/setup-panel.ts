import {
  imageLocation$,
  setupImagePanel$,
  selectGalleryImage$,
} from "./image-panel.ts";
import { libraryArtifactId$ } from "../artifacts-page/artifact-location.ts";
import { artifactCatalogSidebar } from "../artifacts-page/artifact-catalog-instance.ts";
import { setupBrowserPanel$ } from "./browser-panel.ts";
import { command, computed, state } from "ccstate";
import { authenticatedSessionKey$ } from "../auth.ts";
import { setupToolPanel$, toolPanel$ } from "./tool-panel.ts";
import { setAblyLoop$ } from "../realtime.ts";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { pathParams$, searchParams$ } from "../route.ts";
import { projects$ } from "../projects/projects.ts";
import {
  gitProjectId$,
  setupGitPanel$,
  folderKey,
} from "../projects/project-git.ts";
import {
  gitSelection$,
  syncGitDetail$,
} from "../projects/project-git-review.ts";
import { resetQueueQuantity$ } from "../queue-page/queue-panel-state.ts";
import { detach, Reason, resetSignal } from "../utils.ts";
import { createThreadMetaLookup } from "./chat-thread-event-sourcing.ts";
import {
  clearPanelThread$,
  currentLeftThread$,
  currentRightThread$,
  setupRightThread$,
  setupRightThreadNotFound$,
} from "./chat-thread-panes.ts";
import { setupMailPanel$, selectMailPanel$ } from "./mail-panel.ts";
import { threadMailLocation$ } from "./thread-mail-location.ts";

const resolveRightThreadMeta$ = createThreadMetaLookup();
const setupThreadPanel$ = command(
  async ({ get, set }, id: string, signal: AbortSignal) => {
    if (get(searchParams$).get("panel") === "attachment") {
      const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
        (pane) => {
          return pane?.threadId === id;
        },
      );
      if (thread) {
        set(thread.panel.artifactDetails.restartRequests$, signal);
      }
      return;
    }
    const { meta } = await set(resolveRightThreadMeta$, id, signal);
    signal.throwIfAborted();
    if (meta) {
      await set(setupRightThread$, meta, signal);
    } else {
      await set(setupRightThreadNotFound$, id, signal);
    }
  },
);

// Register only parameters that replace an owner. A new file, mail selection
// or device tab must leave its enclosing panel alive.
const panels = {
  image: ["threadId", "groupId"],
  chat: ["threadId"],
  git: ["projectId"],
  mail: ["threadId"],
  mails: ["threadId"],
  "mail-batch": ["threadId"],
  browser: ["threadId"],
  artifacts: ["threadId"],
  artifact: ["threadId", "artifactId"],
  attachment: ["threadId"],
  computers: ["threadId"],
  automations: ["threadId"],
  queue: [],
  terminal: ["connectionId", "projectId"],
  desktop: ["connectionId", "projectId"],
  dashboard: ["connectionId", "projectId"],
} as const;
function isPanel(id: string | null): id is keyof typeof panels {
  return id !== null && Object.hasOwn(panels, id);
}

function panelKind(id: keyof typeof panels) {
  return id === "dashboard" || id === "desktop" || id === "terminal"
    ? "node"
    : id;
}

const currentPanel$ = computed((get) => {
  const params = get(searchParams$);
  const id = params.get("panel");
  if (!isPanel(id)) {
    return null;
  }
  if (id === "image" && !get(imageLocation$)) {
    return null;
  }
  const mail = get(threadMailLocation$);
  if ((id === "mail" || id === "mails" || id === "mail-batch") && !mail) {
    return null;
  }
  const projectId = id === "git" ? get(gitProjectId$) : null;
  const project =
    projectId &&
    get(projects$).find((p) => {
      return p.id === projectId;
    });
  const folder =
    project && project.connectionId && project.path
      ? { connectionId: project.connectionId, path: project.path }
      : null;
  const threadId =
    params.get("threadId") ??
    (id === "attachment" ? get(pathParams$)?.threadId : null);
  const list = mail?.view === "list";
  const kind = panelKind(id);
  const key = JSON.stringify([
    get(authenticatedSessionKey$),
    kind,
    ...panels[id].map((name) => {
      return params.get(name);
    }),
    list,
    projectId,
    folder && folderKey(folder),
  ]);
  return { id, kind, key, folder, threadId, list };
});

const resetPanelSignal$ = resetSignal();
const session$ = state<{
  key: string;
  signal: AbortSignal;
  selection: string;
} | null>(null);
const refreshLibraryPanel$ = command(async ({ set }, signal: AbortSignal) => {
  set(artifactCatalogSidebar.reload$);
  await set(artifactCatalogSidebar.refreshPreviewSessions$, signal);
  return false;
});
export const stopPanel$ = command(({ get, set }) => {
  if (get(session$)) {
    set(resetPanelSignal$);
  }
  set(clearPanelThread$);
});
const startPanel$ = command(({ get, set }, signal: AbortSignal) => {
  const panel = get(currentPanel$);
  if (!panel) {
    return;
  }
  const { kind, threadId, folder } = panel;
  if (
    (kind !== "chat" && kind !== "attachment") ||
    get(currentRightThread$)?.threadId !== threadId
  ) {
    set(clearPanelThread$);
  }
  if (kind === "image") {
    detach(set(setupImagePanel$, signal), Reason.Daemon);
    return;
  }
  if (get(toolPanel$)) {
    detach(set(setupToolPanel$, signal), Reason.Daemon);
  }
  if (kind === "browser" && typeof threadId === "string") {
    set(setupBrowserPanel$, threadId, signal);
  }
  if (kind === "git" && folder) {
    set(setupGitPanel$, folder, signal);
  }
  if (kind === "queue") {
    set(resetQueueQuantity$);
  }
  if (get(threadMailLocation$)) {
    set(setupMailPanel$, signal);
  }
  const libraryId = get(libraryArtifactId$);
  if (libraryId) {
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: artifactChangedTopic,
        loopCommand$: refreshLibraryPanel$,
      },
      signal,
    );
    signal.addEventListener(
      "abort",
      () => {
        set(artifactCatalogSidebar.close$);
      },
      { once: true },
    );
    detach(
      set(artifactCatalogSidebar.openArtifact$, libraryId, signal),
      Reason.Daemon,
    );
  }
  if (
    (kind === "chat" || kind === "attachment") &&
    typeof threadId === "string"
  ) {
    detach(set(setupThreadPanel$, threadId, signal), Reason.Daemon);
  }
});

export const setupPanel$ = command(({ get, set }, parent: AbortSignal) => {
  if (parent.aborted) {
    return;
  }
  const panel = get(currentPanel$);
  const previous = get(session$);
  if (!panel) {
    set(stopPanel$);
    return;
  }
  const { key, id, list } = panel;
  const selection = JSON.stringify(
    id === "image"
      ? get(imageLocation$)?.imageId
      : id === "git"
        ? get(gitSelection$)
        : get(threadMailLocation$),
  );
  if (previous?.key === key && previous.selection === selection) {
    return;
  }
  const changed = previous?.key !== key;
  const signal = changed ? set(resetPanelSignal$, parent) : previous.signal;
  set(session$, { key, signal, selection });
  if (changed) {
    signal.addEventListener(
      "abort",
      () => {
        set(session$, null);
      },
      { once: true },
    );
    set(startPanel$, signal);
  } else if (id === "image") {
    set(selectGalleryImage$, signal);
  }
  if (id === "git") {
    set(syncGitDetail$, signal);
  }
  if ((id === "mail" || id === "mail-batch") && !list) {
    detach(set(selectMailPanel$, signal), Reason.Daemon);
  }
});
