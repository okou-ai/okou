import {
  changePanel$,
  PANEL_SEARCH_PARAMS,
  commitPanel$,
} from "./panel-location.ts";

import type { NodeTab } from "../remote-node.ts";
import { command, computed, state } from "ccstate";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-pane-state.ts";
import type { BrowserSessionSignals } from "./browser-session-block.ts";
import type { ChatPanelSignals } from "./chat-panel-signals.ts";
import type { MailDraftSignals } from "./mail-draft.ts";
import type { MailDraftBatchSignals } from "./mail-draft-batch.ts";
import type {
  ArtifactRefInput,
  ThreadPanelOpenTarget,
  ThreadPanelTarget,
} from "./thread-panel.ts";
import { pageSignal$, pageVersion$ } from "../page-signal.ts";
import { detach, onDomEventFn, onRef, Reason, resetSignal } from "../utils.ts";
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
    if (!panel || panel === "chat" || panel === "git") {
      return null;
    }
    const mailLocation = get(threadMailLocation$);
    if (mailLocation?.view === "list") {
      return null;
    }
    const id =
      mailLocation?.threadId ??
      get(searchParams$).get("threadId") ??
      get(pathParams$)?.threadId;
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
    const active = get(activeThreadPanel$);
    if (active?.target.type === "artifact") {
      set(active.thread.panel.imageCanvas.syncLayout$);
    } else if (active?.target.type === "browser") {
      set(active.thread.browserSessionSignals.browser.syncLayout$, motion);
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
    set(dismissPreviousPanel$, thread);
    set(thread.panel.openAttachment$, input, signal);
  },
);

export const closeThreadMailDraft$ = command(
  ({ get, set }, thread: ChatPanelSignals, draft: MailDraftSignals): void => {
    const target = get(thread.panel.target$);
    if (target?.type === "email-draft" && target.signals === draft) {
      set(thread.panel.close$);
    }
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
    set(catalog.selectArtifact$, null);
    if (mode === "refresh") {
      set(catalog.reload$);
    } else {
      set(catalog.reloadSelectedArtifactDetail$);
    }
  },
);

export const openProjectGit$ = command(
  ({ get, set }, projectId: string, thread: ChatPanelSignals) => {
    set(prepareNarrowPanelScroll$);
    set(dismissPreviousPanel$);
    set(
      changePanel$,
      get(pathParams$)?.threadId === thread.threadId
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

/** Publish the prepared destination before waiting for its row reads. */
const navigatePreparedThreadMail$ = command(
  (
    { get, set },
    thread: ChatPanelSignals,
    destination: ThreadMailDestination,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const { params, hash } = threadMailRoute(
      get(searchParams$),
      get(hash$),
      thread.threadId,
      destination,
    );
    if (
      params.toString() === get(searchParams$).toString() &&
      hash === get(hash$)
    ) {
      return;
    }
    for (const pane of [get(currentLeftThread$), get(currentRightThread$)]) {
      if (pane) {
        set(pane.panel.dismiss$);
      }
    }
    if (destination.view === "detail" || destination.view === "batch") {
      set(prepareNarrowPanelScroll$);
    }
    if (destination.view === "detail") {
      set(thread.mail.prepareDraft$, destination.mailDraftId, signal);
    }
    set(commitPanel$, params);
    detach(
      set(refreshWorkspaceLayout$, signal),
      Reason.DomCallback,
      "mail workspace navigation",
    );
  },
);

/** Opening a batch prepares the review without sending. */
export const navigateThreadMail$ = command(
  async (
    { get, set },
    thread: ChatPanelSignals,
    destination: ThreadMailDestination,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    if (destination.view !== "batch") {
      set(navigatePreparedThreadMail$, thread, destination, signal);
      return;
    }
    const signals = set(thread.mailDraftBatch.register$, destination.batchId);
    set(thread.mailDraftBatch.subscribe$, signal);
    const stored = await set(signals.preparePanel$, signal);
    signal.throwIfAborted();
    if (!stored) {
      return;
    }
    set(navigatePreparedThreadMail$, thread, destination, signal);
    // Refresh the batch card summary after the streaming review settles so
    // any status changes discovered during review appear on the chat card.
    await get(signals.rows$);
    signal.throwIfAborted();
    set(signals.reloadBatch$);
  },
);

export const openThreadMailList$ = command(
  ({ get, set }, thread: ChatPanelSignals) => {
    set(
      navigatePreparedThreadMail$,
      thread,
      { view: "list" },
      get(pageSignal$),
    );
  },
);

const resetBatchOpen$ = resetSignal();

/** A batch card opens its exact URL-backed subset, never the whole thread list. */
export const openThreadMailBatch$ = command(
  async (
    { get, set },
    signals: MailDraftBatchSignals,
    pageSignal: AbortSignal,
  ): Promise<void> => {
    const signal = set(resetBatchOpen$, pageSignal);
    const previousSidebar = get(activeThreadPanel$)?.target;
    const previousMail = get(threadMailLocation$);
    const stored = await get(signals.storedBatch$);
    signal.throwIfAborted();
    // A delayed card click must not replace a newer sidebar destination.
    if (
      !stored ||
      previousSidebar !== get(activeThreadPanel$)?.target ||
      previousMail !== get(threadMailLocation$)
    ) {
      return;
    }
    const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
      (candidate) => {
        return candidate?.threadId === signals.threadId;
      },
    );
    if (thread) {
      await set(
        navigateThreadMail$,
        thread,
        { view: "batch", batchId: signals.batchId },
        signal,
      );
    }
  },
);

/** Inline cards keep their direct-detail navigation, now represented in the URL. */
export const openThreadMailDraft$ = command(
  ({ get, set }, signals: MailDraftSignals) => {
    const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
      (candidate) => {
        return candidate?.threadId === signals.threadId;
      },
    );
    if (thread) {
      const location = get(threadMailLocation$);
      const batchId =
        location?.threadId === thread.threadId
          ? location.view === "batch"
            ? location.batchId
            : location.view === "detail"
              ? location.fromBatchId
              : undefined
          : undefined;
      const batch = get(thread.mailDraftBatch.values$).find((candidate) => {
        return candidate.batchId === batchId;
      });
      set(
        navigatePreparedThreadMail$,
        thread,
        {
          view: "detail",
          mailDraftId: signals.mailDraftId,
          ...(batch &&
          get(batch.memberDrafts$).some((draft) => {
            return draft.mailDraftId === signals.mailDraftId;
          })
            ? { fromBatchId: batch.batchId }
            : {}),
        },
        get(pageSignal$),
      );
    }
  },
);

// Project and new-chat composers have no thread to own their sidebar.
type RemoteTarget = Extract<ThreadPanelTarget, { type: NodeTab }>;
const workspaceRemote$ = state<(RemoteTarget & { page: number }) | null>(null);
export const workspacePanelTarget$ = computed((get) => {
  const target = get(workspaceRemote$);
  const params = get(searchParams$);
  return target?.page === get(pageVersion$) &&
    target.type === params.get("panel") &&
    target.connectionId === params.get("connectionId")
    ? target
    : null;
});
export const closeWorkspacePanel$ = command(({ get, set }) => {
  set(workspaceRemote$, null);
  set(changePanel$, null);
  detach(set(restoreNarrowPanelScroll$, get(pageSignal$)), Reason.DomCallback);
});

export const openThreadRemote$ = command(
  ({ get, set }, threadId: string | undefined, target: RemoteTarget) => {
    if (!threadId) {
      set(workspaceRemote$, {
        page: get(pageVersion$),
        ...target,
      });
      set(changePanel$, {
        panel: target.type,
        connectionId: target.connectionId,
      });
      return;
    }
    const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
      (candidate) => {
        return candidate?.threadId === threadId;
      },
    );
    if (thread) {
      set(openOnThread$, thread, target, get(pageSignal$));
    }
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
    signals: BrowserSessionSignals,
    live: boolean,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const alreadySelected =
      get(activePanelBrowserThreadId$) === signals.threadId;
    // Select viewer acquisition before Start captures its async owner.
    set(openThreadBrowserSession$, signals.threadId);
    if (live && !alreadySelected) {
      await set(signals.start$, signal);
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
export const activePanelMailDraftId$ = computed((get): string | null => {
  const active = get(activeThreadPanel$);
  return active?.target.type === "email-draft"
    ? active.target.signals.mailDraftId
    : null;
});

export const activePanelMailDraftBatch$ = computed(
  (get): MailDraftBatchSignals | null => {
    const active = get(activeThreadPanel$);
    return active?.target.type === "email-batch" ? active.target.signals : null;
  },
);

export const activePanelBrowserThreadId$ = computed((get): string | null => {
  const active = get(activeThreadPanel$);
  return active?.target.type === "browser" ? active.thread.threadId : null;
});
