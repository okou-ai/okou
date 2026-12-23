import { galleryImageId } from "./image-gallery.ts";
import { imagePanelCanvas, imageLocation$ } from "./image-panel.ts";
import { mailPanelTarget$ } from "./mail-panel.ts";
import {
  changePanel$,
  PANEL_SEARCH_PARAMS,
  commitPanel$,
} from "./panel-location.ts";

import type { NodeTab } from "../remote-node.ts";
import { command, computed } from "ccstate";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-pane-state.ts";
import { browserPanel$ } from "./browser-panel.ts";
import type { ChatPanelSignals } from "./chat-panel-signals.ts";

import type {
  ArtifactRefInput,
  ThreadPanelOpenTarget,
  ThreadPanelTarget,
} from "./thread-panel.ts";
import { pageSignal$ } from "../page-signal.ts";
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
import { hash$, pathname$, pathParams$, searchParams$ } from "../route.ts";
import {
  threadMailLocation$,
  threadMailRoute,
  type ThreadMailDestination,
} from "./thread-mail-location.ts";

// ---------------------------------------------------------------------------
// URL selection identifies the only thread that can own the panel session.
export const activeThreadPanel$ = computed(
  (
    get,
  ): {
    readonly thread: ChatPanelSignals;
    readonly target: ThreadPanelTarget;
    readonly animateEntry: boolean;
  } | null => {
    const panel = get(searchParams$).get("panel");
    if (
      !panel ||
      panel === "image" ||
      panel === "mail" ||
      panel === "chat" ||
      panel === "git" ||
      panel === "queue"
    ) {
      return null;
    }
    const id = get(searchParams$).get("threadId") ?? get(pathParams$)?.threadId;
    const left = get(currentLeftThread$);
    const thread = left?.threadId === id ? left : get(currentRightThread$);
    if (!thread || thread.threadId !== id) {
      return null;
    }
    const target = get(thread.panel.target$);
    return target
      ? { thread, target, animateEntry: get(thread.panel.animateEntry$) }
      : null;
  },
);

export const activeThreadPanelFullscreen$ = computed((get) => {
  const active = get(activeThreadPanel$);
  return active ? get(active.thread.panel.fullscreen$) : false;
});

/** Geometry is acknowledged by its hosts, independently of remote connections. */
const syncSidebarViewport$ = command(
  ({ get, set }, motion: TabStripMotion | null): void => {
    if (get(imageLocation$)) {
      set(imagePanelCanvas.syncLayout$);
    }
    const active = get(activeThreadPanel$);
    if (active?.target.type === "artifact") {
      set(active.thread.panel.imageCanvas.syncLayout$);
    } else if (active?.target.type === "browser") {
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
    const previous = get(searchParams$);
    if (
      window.location.pathname !== get(pathname$) ||
      PANEL_SEARCH_PARAMS.every((key) => {
        return next.get(key) === previous.get(key);
      })
    ) {
      return;
    }
    set(prepareNarrowPanelScroll$);
    await set(restoreNarrowPanelScroll$, signal);
  },
);

/** The shared shell owns the sibling list and utility panel transition listeners. */
export const threadPanelLayoutRootRef$ = onRef(
  command(
    async (
      { get, set },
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
      window.addEventListener(
        "popstate",
        onDomEventFn(async () => {
          await set(restorePanelScroll$, get(pageSignal$));
        }),
        { capture: true, signal },
      );
      await set(refreshWorkspaceLayout$, signal);
    },
  ),
);

const dismissPreviousPanel$ = command(
  ({ get, set }, next?: ChatPanelSignals) => {
    const previous = get(activeThreadPanel$)?.thread;
    if (previous && previous !== next) {
      set(previous.panel.dismiss$);
    }
  },
);

const openOnThread$ = command(
  (
    { set },
    thread: ChatPanelSignals,
    target: ThreadPanelOpenTarget,
    signal: AbortSignal,
  ): void => {
    signal.throwIfAborted();
    set(dismissPreviousPanel$, thread);
    set(thread.panel.open$, target, signal);
  },
);

const openAttachmentOnThread$ = command(
  (
    { set },
    thread: ChatPanelSignals,
    input: ArtifactRefInput,
    signal: AbortSignal,
  ): void => {
    signal.throwIfAborted();
    if (typeof input !== "string" && "groupId" in input && input.groupId) {
      set(prepareNarrowPanelScroll$);
      set(dismissPreviousPanel$);
      set(changePanel$, {
        panel: "image",
        threadId: thread.threadId,
        groupId: input.groupId,
        imageId: galleryImageId(input.url),
      });
      return;
    }
    set(dismissPreviousPanel$, thread);
    set(thread.panel.openAttachment$, input, signal);
  },
);

/** The deleted output's sidebar disappears; keyboard input returns to its chat. */
export const closeDeletedThreadArtifact$ = command(
  ({ set }, thread: ChatPanelSignals, signal: AbortSignal) => {
    set(thread.panel.close$);
    animationFrame(
      () => {
        set(thread.composer.editor.focus$);
      },
      { signal },
    );
  },
);

export const openThreadArtifacts$ = command(
  ({ get, set }, thread: ChatPanelSignals, mode: "reuse" | "refresh") => {
    set(openOnThread$, thread, { type: "artifacts" }, get(pageSignal$));
    const catalog = thread.panel.artifactCatalog;

    if (mode === "refresh") {
      set(catalog.reload$);
    } else {
      set(catalog.reloadSelectedArtifactDetail$);
    }
  },
);

export const openQueuePanel$ = command(({ set }) => {
  set(prepareNarrowPanelScroll$);
  set(dismissPreviousPanel$);
  set(changePanel$, { panel: "queue" });
});

export const openProjectGit$ = command(
  ({ get, set }, projectId: string, threadId: string) => {
    set(prepareNarrowPanelScroll$);
    set(dismissPreviousPanel$);
    set(
      changePanel$,
      get(pathParams$)?.threadId === threadId
        ? { panel: "git" }
        : { panel: "git", projectId },
    );
  },
);

export const openThreadComputers$ = command(
  ({ get, set }, thread: ChatPanelSignals) => {
    set(openOnThread$, thread, { type: "remote-access" }, get(pageSignal$));
  },
);

export const openThreadAutomations$ = command(
  ({ get, set }, thread: ChatPanelSignals) => {
    set(openOnThread$, thread, { type: "automations" }, get(pageSignal$));
    set(thread.headerAutomations.reloadAutomations$);
  },
);

/** Open a directory summary through the existing on-demand detail preview. */
export const openThreadCatalogArtifact$ = command(
  async (
    { set },
    thread: ChatPanelSignals,
    artifactId: string,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    set(dismissPreviousPanel$, thread);
    await set(thread.panel.openCatalogArtifact$, artifactId, signal);
  },
);

export const navigateThreadMail$ = command(
  (
    { get, set },
    threadId: string,
    destination: ThreadMailDestination,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const { params } = threadMailRoute(
      get(searchParams$),
      get(hash$),
      threadId,
      destination,
    );
    set(dismissPreviousPanel$);
    if (destination.view !== "list") {
      set(prepareNarrowPanelScroll$);
    }
    set(commitPanel$, params);
    detach(
      set(refreshWorkspaceLayout$, signal),
      Reason.DomCallback,
      "mail workspace navigation",
    );
  },
);

export const openThreadMailList$ = command(
  ({ get, set }, thread: ChatPanelSignals) => {
    set(
      navigateThreadMail$,
      thread.threadId,
      { view: "list" },
      get(pageSignal$),
    );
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
  ({ get, set }, threadId: string | undefined, mailDraftId: string) => {
    if (!threadId) {
      return;
    }
    const batch = get(mailPanelTarget$);
    const fromBatchId =
      batch?.type === "email-batch" &&
      batch.threadId === threadId &&
      get(batch.signals.memberDrafts$).some((draft) => {
        return draft.mailDraftId === mailDraftId;
      })
        ? batch.signals.batchId
        : undefined;
    set(
      navigateThreadMail$,
      threadId,
      { view: "detail", mailDraftId, fromBatchId },
      get(pageSignal$),
    );
  },
);

// Project and new-chat composers have no thread to own their sidebar.
type RemoteTarget = { type: NodeTab; connectionId: string; projectId?: string };

export const closeWorkspacePanel$ = command(({ get, set }) => {
  set(changePanel$, null);
  detach(set(restoreNarrowPanelScroll$, get(pageSignal$)), Reason.DomCallback);
});

export const openThreadRemote$ = command(
  ({ get, set }, threadId: string | undefined, target: RemoteTarget) => {
    set(dismissPreviousPanel$);
    set(prepareNarrowPanelScroll$);
    set(changePanel$, {
      panel: target.type,
      connectionId: target.connectionId,
      projectId: target.projectId,
      threadId: threadId === get(pathParams$)?.threadId ? undefined : threadId,
    });
  },
);

export const openThreadBrowserSession$ = command(
  ({ get, set }, threadId: string) => {
    const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
      (candidate) => {
        return candidate?.threadId === threadId;
      },
    );
    if (!thread) {
      return;
    }
    set(openOnThread$, thread, { type: "browser" }, get(pageSignal$));
  },
);

export const openThreadBrowserSessionCard$ = command(
  async (
    { get, set },
    threadId: string,
    live: boolean,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const previous = get(browserPanel$);
    set(openThreadBrowserSession$, threadId);
    const viewer = get(browserPanel$);
    if (live && viewer && viewer !== previous && viewer.threadId === threadId) {
      await set(viewer.start$, signal);
    }
  },
);

/**
 * Promote a message attachment into the panel of its viewing Chat.
 */
export const openThreadArtifactSplitView$ = command(
  ({ get, set }, input: ArtifactRefInput, threadId?: string): boolean => {
    if (threadId) {
      return set(openArtifactSidebar$, input, threadId);
    }
    const thread = get(currentLeftThread$) ?? get(currentRightThread$);
    if (!thread) {
      return false;
    }
    set(openAttachmentOnThread$, thread, input, get(pageSignal$));
    return true;
  },
);

/** Open directly on the initiating thread, replacing any utility panel. */
export const openArtifactSidebar$ = command(
  ({ get, set }, input: ArtifactRefInput, threadId?: string): boolean => {
    const left = get(currentLeftThread$);
    const right = get(currentRightThread$);
    const thread = threadId
      ? [left, right].find((candidate) => {
          return candidate?.threadId === threadId;
        })
      : (get(activeThreadPanel$)?.thread ?? left ?? right);
    if (!thread) {
      return false;
    }
    set(openAttachmentOnThread$, thread, input, get(pageSignal$));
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
  const active = get(activeThreadPanel$);
  return active?.target.type === "browser" ? active.thread.threadId : null;
});
