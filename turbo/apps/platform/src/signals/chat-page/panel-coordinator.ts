import type { NodeTool } from "../panel-routes.ts";
import {
  navigatePanel$,
  updatePanelSearchParams$,
  panelRouteParams$,
  pathname$,
  panelQuery,
  panelSearchParams$,
} from "../route.ts";
import { toolPanel$ } from "./tool-panel.ts";
import { attachmentPanelId } from "./attachment-panel.ts";
import { galleryImageId } from "./image-gallery.ts";
import { imagePanelCanvas, imageLocation$ } from "./image-panel.ts";
import { panelParams } from "./panel-location.ts";

import { projects$ } from "../projects/projects.ts";

import { nodePanel$, requestSelectedViewer$ } from "../remote-node.ts";
import { command, computed } from "ccstate";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-pane-state.ts";
import { browserPanel$ } from "./browser-panel.ts";
import type { ChatPanelSignals } from "./chat-panel-signals.ts";

import { detach, onDomEventFn, onRef, Reason } from "../utils.ts";
import {
  mountWorkspaceLayout$,
  refreshWorkspaceLayout$,
} from "./workspace-layout.ts";
import {
  prepareNarrowPanelScroll$,
  restoreChatLayoutScroll$,
  restoreNarrowPanelScroll$,
} from "./chat-layout.ts";
import { artifactCatalogSidebar } from "../artifacts-page/artifact-catalog-instance.ts";
import { shellDocumentAttributesRef$ } from "../theme.ts";
import type { TabStripMotion } from "../browser/tab-strip.ts";
import { createThreadPanelLayoutMotion } from "./workspace-panel-motion.ts";
import { workspaceResizing$ } from "./workspace-resize.ts";
import { animationFrame } from "signal-timers";
import {
  threadMailLocation$,
  threadMailParams,
  type ThreadMailDestination,
} from "./thread-mail-location.ts";

/** Geometry is acknowledged by its hosts, independently of remote connections. */
const syncSidebarViewport$ = command(
  ({ get, set }, motion: TabStripMotion | null): void => {
    if (get(imageLocation$)) {
      set(imagePanelCanvas.syncLayout$);
    }
    const active = get(toolPanel$);
    if (active && get(active.panel.target$)?.type === "artifact") {
      set(active.panel.imageCanvas.syncLayout$);
    } else {
      const viewer = get(browserPanel$);
      if (viewer) {
        set(viewer.browser.syncLayout$, motion);
      }
    }
  },
);
const panelMotion = createThreadPanelLayoutMotion(syncSidebarViewport$);
const prepareChatListLayout$ = command(({ get, set }, targetWidth: number) => {
  return set(
    panelMotion.prepareChatList$,
    targetWidth,
    get(workspaceResizing$),
  );
});
/** Synchronize workspace resources after the initiating command has awaited paint. */
const synchronizeWorkspaceLayout$ = command(
  async (
    { get, set },
    preparation: object | undefined,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    set(panelMotion.commit$, preparation);
    const artifactOpen = get(artifactCatalogSidebar.open$);
    signal.throwIfAborted();
    if (artifactOpen) {
      set(artifactCatalogSidebar.imageCanvas.syncLayout$);
    }
    await set(restoreChatLayoutScroll$, signal);
  },
);

// Capture before the route's bubble-phase popstate handler publishes the mail
// destination. History is a navigation command, not a render/layout receipt.
const restorePanelScroll$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const next = new URLSearchParams(window.location.search);
    const previous = get(panelRouteParams$);
    if (
      window.location.pathname !== get(pathname$) ||
      panelQuery(next) === panelQuery(previous)
    ) {
      return;
    }
    set(prepareNarrowPanelScroll$);
    await set(restoreNarrowPanelScroll$, signal);
  },
);

// The shell survives navigation. A pending history restore belongs only to
// the route that captured the old reading position.
export const setupPanelHistory$ = command(({ set }, signal: AbortSignal) => {
  window.addEventListener(
    "popstate",
    onDomEventFn(() => {
      return set(restorePanelScroll$, signal);
    }),
    { capture: true, signal },
  );
});

/** The shared shell owns the sibling list and utility panel transition listeners. */
export const threadPanelLayoutRootRef$ = onRef(
  command(
    async (
      { set },
      root: HTMLDivElement,
      signal: AbortSignal,
    ): Promise<void> => {
      const releaseAttributes = set(shellDocumentAttributesRef$, root);
      signal.addEventListener(
        "abort",
        () => {
          releaseAttributes?.();
        },
        {
          once: true,
        },
      );
      set(panelMotion.mount$, root, signal);
      set(
        mountWorkspaceLayout$,
        root,
        {
          prepareChatList$: prepareChatListLayout$,
          cancelChatList$: panelMotion.cancelChatList$,
        },
        synchronizeWorkspaceLayout$,
        signal,
      );
      const refresh = onDomEventFn(async () => {
        await set(refreshWorkspaceLayout$, signal);
      });
      for (const type of ["transitionend", "transitioncancel"] as const) {
        root.addEventListener(
          type,
          (event) => {
            if (
              event.target instanceof HTMLElement &&
              event.target.matches("[data-sidebar-layout-owner]") &&
              (event.propertyName === "width" ||
                event.propertyName === "flex-basis")
            ) {
              refresh(event);
            }
          },
          { signal },
        );
      }
      window.addEventListener("resize", refresh, { signal });
      await set(refreshWorkspaceLayout$, signal);
    },
  ),
);

/** The deleted output's sidebar disappears; keyboard input returns to its chat. */
export const closeDeletedThreadArtifact$ = command(
  ({ get, set }, thread: ChatPanelSignals, signal: AbortSignal) => {
    set(closeWorkspacePanel$, signal);
    animationFrame(
      () => {
        if (
          get(panelSearchParams$).has("pnl_type") ||
          get(currentLeftThread$) !== thread
        ) {
          return;
        }
        set(thread.composer.editor.focus$);
      },
      { signal },
    );
  },
);

export const openThreadArtifacts$ = command(
  ({ set }, threadId: string | null) => {
    set(
      navigatePanel$,
      panelParams({
        type: "artifacts",
        threadId: threadId || undefined,
      }),
    );
  },
);

export const expandWorkspacePanel$ = command(({ get, set }) => {
  set(prepareNarrowPanelScroll$);
  const params = new URLSearchParams(get(panelRouteParams$));
  params.delete("pnl_collapsed");
  set(updatePanelSearchParams$, params);
});

export const openQueuePanel$ = command(({ set }) => {
  set(prepareNarrowPanelScroll$);
  set(navigatePanel$, panelParams({ type: "queue" }));
});

export const openThreadComputers$ = command(
  ({ set }, threadId: string | null) => {
    set(prepareNarrowPanelScroll$);
    set(
      navigatePanel$,
      panelParams({ type: "computers", threadId: threadId ?? undefined }),
    );
  },
);
export const openThreadAutomations$ = command(({ set }, threadId: string) => {
  set(prepareNarrowPanelScroll$);
  set(navigatePanel$, panelParams({ type: "automations", threadId }));
});
export const openThreadCatalogArtifact$ = command(
  ({ set }, threadId: string, artifactId: string) => {
    set(prepareNarrowPanelScroll$);
    set(
      navigatePanel$,
      panelParams({
        type: "artifact",
        threadId,
        artifactId,
      }),
    );
  },
);

export const navigateThreadMail$ = command(
  (
    { get, set },
    threadId: string,
    destination: ThreadMailDestination,
    signal: AbortSignal,
  ) => {
    if (signal.aborted) {
      return;
    }
    const params = threadMailParams(
      get(panelSearchParams$),
      threadId,
      destination,
    );
    set(prepareNarrowPanelScroll$);
    set(navigatePanel$, params);
    detach(
      set(refreshWorkspaceLayout$, signal),
      Reason.DomCallback,
      "mail workspace navigation",
    );
  },
);

export const openThreadMailList$ = command(
  ({ set }, threadId: string, signal: AbortSignal) => {
    set(navigateThreadMail$, threadId, { view: "list" }, signal);
  },
);

export const openThreadMailBatch$ = command(
  (
    { set },
    threadId: string | undefined,
    batchId: string,
    signal: AbortSignal,
  ) => {
    if (threadId) {
      set(navigateThreadMail$, threadId, { view: "batch", batchId }, signal);
    }
  },
);

export const openThreadMailDraft$ = command(
  (
    { set },
    threadId: string | undefined,
    mailDraftId: string,
    signal: AbortSignal,
  ) => {
    if (!threadId) {
      return;
    }
    set(navigateThreadMail$, threadId, { view: "detail", mailDraftId }, signal);
  },
);

// Project and new-chat composers have no thread to own their sidebar.
type RemoteTarget = {
  type: NodeTool;
  deviceId: string;
  projectId?: string;
  agentSession?: string;
};

export const closeWorkspacePanel$ = command(({ set }, signal: AbortSignal) => {
  if (signal.aborted) {
    return;
  }
  set(navigatePanel$, new URLSearchParams());
  detach(set(restoreNarrowPanelScroll$, signal), Reason.DomCallback);
});

export const popOutMacAgent$ = command(({ get, set }, signal: AbortSignal) => {
  const node = get(nodePanel$);
  if (!signal.aborted && node && set(node.popOutAgent$)) {
    set(closeWorkspacePanel$, signal);
  }
});

export const openThreadRemote$ = command(
  ({ set }, threadId: string | undefined, target: RemoteTarget) => {
    set(prepareNarrowPanelScroll$);
    set(
      navigatePanel$,
      panelParams({
        type: "node",
        tool: target.type === "dashboard" ? undefined : target.type,
        deviceId: target.deviceId,
        projectId: target.projectId,
        agentSession: target.agentSession,
        threadId,
      }),
    );
    if (target.type === "desktop" || target.type === "terminal") {
      set(requestSelectedViewer$);
    }
  },
);

export const openPanelRemote$ = command(
  ({ get, set }, target: RemoteTarget) => {
    const threadId = get(panelSearchParams$).get("pnl_threadId") ?? undefined;
    set(openThreadRemote$, threadId, target);
  },
);

export const openProjectGit$ = command(({ get, set }, projectId: string) => {
  const project = get(projects$).find((item) => {
    return item.id === projectId;
  });
  if (project?.deviceId && project.path) {
    set(openThreadRemote$, undefined, {
      type: "project",
      deviceId: project.deviceId,
      projectId,
    });
  }
});

export const openThreadBrowserSession$ = command(
  ({ set }, threadId: string) => {
    set(prepareNarrowPanelScroll$);
    set(navigatePanel$, panelParams({ type: "browser", threadId }));
  },
);

/** Only durable identifiers belong in a panel URL. */
export const openArtifactSidebar$ = command(
  (
    { get, set },
    ref: {
      url?: string;
      file?: File;
      groupId?: string;
      threadId?: string;
    },
  ): boolean => {
    if (ref.file || !ref.url) {
      return false;
    }
    const threadId =
      ref.threadId ??
      get(currentLeftThread$)?.threadId ??
      get(currentRightThread$)?.threadId;
    if (!threadId) {
      return false;
    }
    const attachmentId = attachmentPanelId(ref.url);
    if (!ref.groupId && !attachmentId) {
      return false;
    }
    set(prepareNarrowPanelScroll$);
    set(
      navigatePanel$,
      panelParams(
        ref.groupId
          ? {
              type: "image",
              threadId,
              groupId: ref.groupId,
              imageId: galleryImageId(ref.url),
            }
          : {
              type: "attachment",
              threadId,
              attachmentId,
            },
      ),
    );
    return true;
  },
);

/**
 * Card selection indicators for which mail draft / browser session the open
 * sidebar is showing, page-wide.
 */
export const activePanelMailDraftId$ = computed((get) => {
  const location = get(threadMailLocation$);
  return location?.view === "detail" ? location.mailDraftId : null;
});

export const activePanelBrowserThreadId$ = computed((get): string | null => {
  const params = get(panelSearchParams$);
  return params.get("pnl_type") === "browser"
    ? params.get("pnl_threadId")
    : null;
});

export const threadToolLocation$ = computed((get) => {
  const params = get(panelSearchParams$);
  return { threadId: params.get("pnl_threadId"), type: params.get("pnl_type") };
});
