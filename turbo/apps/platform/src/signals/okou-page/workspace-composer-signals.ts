import { command, computed, state } from "ccstate";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";
import { activeRoute$ } from "../active-route.ts";
import { rootRecordingEnabled$ } from "../external/feature-switch.ts";
import {
  sendNewThread$,
  sendNewThreadWithoutNavigation$,
} from "../chat-page/optimistic-chat-thread-page.ts";
import type { ChatForwardContext } from "../chat-page/chat-forward.ts";
import {
  createWorkspaceDraftSignals,
  type WorkspaceDraftEntry,
} from "./workspace-draft.ts";
import type { DraftSignals } from "./chat-draft.ts";
import {
  createComposerSignals,
  type ComposerSubmission,
} from "./composer-signals.ts";
import type { ChatEvent } from "../chat-page/chat-event-types.ts";
import { createChatEventProjectionSignals } from "../chat-page/chat-event-projection-signals.ts";
import { createComposerProjectSignals } from "../projects/composer-project.ts";
import {
  chatPageModelSelection$,
  chatPageSelectedModelOauthAvailable$,
  configureChatPageSelectedModel$,
  resetChatPageModelSelection$,
  setChatPageModelSelection$,
} from "./chat-page.ts";

const chatEvents$ = computed((): ChatEvent[] => {
  return [];
});

const setModelSelection$ = command(
  (
    { set },
    selection: ModelProviderSelection | null,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    set(setChatPageModelSelection$, selection);
    return Promise.resolve();
  },
);

const noOpAction$ = command((_context, signal: AbortSignal): Promise<void> => {
  signal.throwIfAborted();
  return Promise.resolve();
});
const noOpEventAction$ = command(
  (_context, _eventId: string, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    return Promise.resolve();
  },
);

interface WorkspaceComposerOptions {
  readonly forward?: ChatForwardContext;
  /**
   * Dialog composers keep their own unsaved drafts. Only computer chats
   * navigate to the new thread after sending.
   */
  readonly dialog?: "stay" | "navigate";
  /** The initial Project for a page's new chat or an in-place fork. */
  readonly projectId?: string;
  /** Names the new thread instead of deriving its title from the message. */
  readonly title?: string;
  readonly onOptimisticSend?: (
    threadId: string,
    submission: ComposerSubmission,
  ) => void;
}

function createSubmitMessage(
  draft: DraftSignals,
  options: WorkspaceComposerOptions,
) {
  return command(
    async (
      { get, set },
      action: "send" | "queue",
      submission: ComposerSubmission,
      signal: AbortSignal,
    ): Promise<boolean> => {
      if (action !== "send") {
        return false;
      }
      signal.throwIfAborted();
      const currentRoute = get(activeRoute$);
      const leftOriginPage =
        get(rootRecordingEnabled$) &&
        currentRoute !== "home" &&
        currentRoute !== "project";
      const send =
        options.dialog === "stay" || leftOriginPage
          ? sendNewThreadWithoutNavigation$
          : sendNewThread$;
      const sent = await set(
        send,
        {
          ...(options.projectId ? { projectId: options.projectId } : {}),
          ...(options.title ? { title: options.title } : {}),
          draft,
          prompt: submission.prompt,
          snapshot: submission.snapshot,
          editorDocument: submission.editorDocument,
          ...(options.dialog ? { preserveWorkspaceDraft: true } : {}),
          ...(options.forward ? { forward: options.forward } : {}),
          onOptimisticSend: options.onOptimisticSend
            ? (threadId) => {
                options.onOptimisticSend?.(threadId, submission);
              }
            : undefined,
        },
        signal,
      );
      if (sent) {
        set(resetChatPageModelSelection$);
      }
      return sent;
    },
  );
}

function createComposerSignalsWithDraft(
  workspaceDraft: WorkspaceDraftEntry,
  options: WorkspaceComposerOptions = {},
) {
  const submitMessage$ = createSubmitMessage(workspaceDraft.draft, options);

  // The Project picker navigates, so an in-place composer only uses its
  // initial Project for creation without exposing that picker.
  const project = options.dialog
    ? undefined
    : createComposerProjectSignals(options.projectId ?? null);
  const composer = createComposerSignals({
    ...(project ? { project } : {}),
    draft: {
      hasUnsavedChanges$: workspaceDraft.hasUnsavedChanges$,
      signals: workspaceDraft.draft,
      load$: options.dialog ? noOpAction$ : workspaceDraft.load$,
      save$: options.dialog ? noOpAction$ : workspaceDraft.queueDraftSync$,
    },
    eventSignals: createChatEventProjectionSignals(chatEvents$, chatEvents$),
    voiceDraftTarget: "new-chat",
    singleLineOnMobile: false,
    forwardComposer: Boolean(options.dialog),
    modelSelection$: chatPageModelSelection$,
    selectedModelOauthAvailable$: chatPageSelectedModelOauthAvailable$,
    setModelSelection$,
    configureSelectedModel$: configureChatPageSelectedModel$,
    submitMessage$,
    cancelRun$: noOpAction$,
    removeAutomationEvent$: noOpEventAction$,
  });
  return project ? { ...composer, project } : composer;
}

export function createComputerChatComposer() {
  return createComposerSignalsWithDraft(createWorkspaceDraftSignals(), {
    dialog: "navigate",
  });
}

export function createForwardChatComposerSignals(
  forward: ChatForwardContext,
  onOptimisticSend: () => void,
  projectId?: string,
) {
  return createComposerSignalsWithDraft(createWorkspaceDraftSignals(), {
    forward,
    dialog: "stay",
    onOptimisticSend,
    projectId,
  });
}

/**
 * A dialog composer that starts a new thread from its own unsaved
 * draft and keeps the current page.
 */
export function createInPlaceChatComposerSignals(
  onOptimisticSend: (threadId: string, submission: ComposerSubmission) => void,
  title: string,
) {
  return createComposerSignalsWithDraft(createWorkspaceDraftSignals(), {
    dialog: "stay",
    onOptimisticSend,
    title,
  });
}

interface WorkspaceComposerContext {
  readonly workspaceDraft: WorkspaceDraftEntry;
  readonly projectId?: string;
}

const internalWorkspaceComposerContext$ =
  state<WorkspaceComposerContext | null>(null);

const forkThreadId$ = state<string | null>(null);

export const setWorkspaceComposerContext$ = command(
  (
    { set },
    context: WorkspaceComposerContext,
    forkThreadId: string | null,
  ): void => {
    set(internalWorkspaceComposerContext$, context);
    set(forkThreadId$, forkThreadId);
  },
);

// Mount the footer ref once the draft merge is visible, without waiting for
// the subsequent save. Only the destination composer owns this highlight.
export const forkLandingReady$ = computed((get) => {
  const context = get(internalWorkspaceComposerContext$);
  return (
    !!context &&
    !!get(forkThreadId$) &&
    !get(context.workspaceDraft.draft.composerDraftHandoff$)
  );
});

export const markForkLanding$ = command(
  ({ get, set }, footer: HTMLElement | null) => {
    const threadId = get(forkThreadId$);
    if (!footer || !threadId) {
      return;
    }
    set(forkThreadId$, null);
    const reference = footer.querySelector<HTMLElement>(
      `[data-chat-thread-mention="${threadId}"]`,
    );
    if (reference) {
      reference.dataset.landed = "";
    }
  },
);

export const workspaceChatComposerSignals$ = computed((get) => {
  const context = get(internalWorkspaceComposerContext$);
  if (!context) {
    throw new Error("Chat composer requires an initialized draft context");
  }
  return createComposerSignalsWithDraft(
    context.workspaceDraft,
    context.projectId ? { projectId: context.projectId } : {},
  );
});
