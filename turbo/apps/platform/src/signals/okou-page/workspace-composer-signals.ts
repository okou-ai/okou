import { command, computed, state } from "ccstate";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";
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
      { set },
      action: "send" | "queue",
      submission: ComposerSubmission,
      signal: AbortSignal,
    ): Promise<boolean> => {
      if (action !== "send") {
        return false;
      }
      signal.throwIfAborted();
      const send =
        options.dialog === "stay"
          ? sendNewThreadWithoutNavigation$
          : sendNewThread$;
      const sent = await set(
        send,
        {
          ...(options.projectId ? { projectId: options.projectId } : {}),
          ...(options.title ? { title: options.title } : {}),
          draft,
          prompt: submission.prompt,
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

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.create.imageSize$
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

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.create.imageSize$
export function createComputerChatComposer() {
  return createComposerSignalsWithDraft(createWorkspaceDraftSignals(), {
    dialog: "navigate",
  });
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.create.imageSize$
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
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.create.imageSize$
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

export const setWorkspaceComposerContext$ = command(
  ({ set }, context: WorkspaceComposerContext): void => {
    set(internalWorkspaceComposerContext$, context);
  },
);

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.create.imageSize$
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
