import {
  updateSearchParams$,
  withoutPanel,
  pathname$,
  searchParams$,
  panelQuery,
} from "../route.ts";
import { toolPanel$ } from "./tool-panel.ts";
import { attachmentPanelId } from "./attachment-panel.ts";
import { galleryImageId } from "./image-gallery.ts";
import { imagePanelCanvas, imageLocation$ } from "./image-panel.ts";
import { mailPanelTarget$ } from "./mail-panel.ts";
import { panelParams } from "./panel-location.ts";

import type { NodeTab } from "../remote-node.ts";
import { command, computed } from "ccstate";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-pane-state.ts";
import { browserPanel$ } from "./browser-panel.ts";
import type { ChatPanelSignals } from "./chat-panel-signals.ts";

import type { ArtifactRefInput } from "./thread-panel.ts";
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
    const previous = get(searchParams$);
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

/** The deleted output's sidebar disappears; keyboard input returns to its chat. */
export const closeDeletedThreadArtifact$ = command(
  ({ set }, thread: ChatPanelSignals, signal: AbortSignal) => {
    set(closeWorkspacePanel$);
    animationFrame(
      () => {
        set(thread.composer.editor.focus$);
      },
      { signal },
    );
  },
);

export const openThreadArtifacts$ = command(
  ({ get, set }, threadId: string) => {
    set(
      updateSearchParams$,
      panelParams(get(searchParams$), {
        type: "artifacts",
        threadId: threadId || undefined,
      }),
    );
  },
);

export const openQueuePanel$ = command(({ get, set }) => {
  set(prepareNarrowPanelScroll$);
  set(updateSearchParams$, panelParams(get(searchParams$), { type: "queue" }));
});

export const openProjectGit$ = command(({ get, set }, projectId: string) => {
  set(prepareNarrowPanelScroll$);
  set(
    updateSearchParams$,
    panelParams(get(searchParams$), { type: "git", projectId }),
  );
});

export const openThreadComputers$ = command(
  ({ get, set }, threadId: string) => {
    set(prepareNarrowPanelScroll$);
    set(
      updateSearchParams$,
      panelParams(get(searchParams$), { type: "computers", threadId }),
    );
  },
);
export const openThreadAutomations$ = command(
  ({ get, set }, threadId: string) => {
    set(prepareNarrowPanelScroll$);
    set(
      updateSearchParams$,
      panelParams(get(searchParams$), { type: "automations", threadId }),
    );
  },
);
export const openThreadCatalogArtifact$ = command(
  ({ get, set }, threadId: string, artifactId: string) => {
    set(prepareNarrowPanelScroll$);
    set(
      updateSearchParams$,
      panelParams(get(searchParams$), {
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
    signal.throwIfAborted();
    const params = threadMailParams(get(searchParams$), threadId, destination);
    set(prepareNarrowPanelScroll$);
    set(updateSearchParams$, params);
    detach(
      set(refreshWorkspaceLayout$, signal),
      Reason.DomCallback,
      "mail workspace navigation",
    );
  },
);

export const openThreadMailList$ = command(({ get, set }, threadId: string) => {
  set(navigateThreadMail$, threadId, { view: "list" }, get(pageSignal$));
});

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
  set(updateSearchParams$, withoutPanel(get(searchParams$)));
  detach(set(restoreNarrowPanelScroll$, get(pageSignal$)), Reason.DomCallback);
});

export const openThreadRemote$ = command(
  ({ get, set }, threadId: string | undefined, target: RemoteTarget) => {
    set(prepareNarrowPanelScroll$);
    set(
      updateSearchParams$,
      panelParams(get(searchParams$), {
        type: target.type,
        connectionId: target.connectionId,
        projectId: target.projectId,
        threadId,
      }),
    );
  },
);

export const openThreadBrowserSession$ = command(
  ({ get, set }, threadId: string) => {
    set(prepareNarrowPanelScroll$);
    set(
      updateSearchParams$,
      panelParams(get(searchParams$), { type: "browser", threadId }),
    );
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

/** An unsaved local File stays in the lightbox until it has a durable id. */
export const openArtifactSidebar$ = command(
  ({ get, set }, ref: ArtifactRefInput, threadId?: string): boolean => {
    if ("file" in ref) {
      return false;
    }
    const owner =
      threadId ??
      get(currentLeftThread$)?.threadId ??
      get(currentRightThread$)?.threadId;
    if (!owner) {
      return false;
    }
    set(prepareNarrowPanelScroll$);
    set(
      updateSearchParams$,
      panelParams(
        get(searchParams$),
        ref.groupId
          ? {
              type: "image",
              threadId: owner,
              groupId: ref.groupId,
              imageId: galleryImageId(ref.url),
            }
          : {
              type: "attachment",
              threadId: owner,
              attachmentId: attachmentPanelId(ref.url),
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
  return get(browserPanel$)?.threadId ?? null;
});

export const threadToolLocation$ = computed((get) => {
  const params = get(searchParams$);
  return { threadId: params.get("pnl_threadId"), type: params.get("pnl_type") };
});
