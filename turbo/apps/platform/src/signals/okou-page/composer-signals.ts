import {
  createGoogleDrivePickerSignals,
  type GoogleDrivePickerSignals,
} from "./google-drive-picker.ts";
import {
  createVoicePlayer,
  type VoicePlayer,
} from "../chat-page/voice-player.ts";
import {
  createComposerTaskChipsSignals,
  type ComposerTaskChipsSignals,
} from "./composer-task-chips.ts";
import {
  createComposerVoiceInputSignals,
  type ComposerVoiceInputOwner,
  type ComposerVoiceInputSignals,
} from "./composer-voice-input.ts";
import type {
  GenerationTemplateRequest,
  ImageAnnotation,
  UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  checkPaidToolForCreation$,
  templatePaidTool,
  type AvailablePaidToolId,
} from "./paid-tools.ts";
import { imageModelContextPart } from "@okouai/api-contracts/contracts/image-model-context";
import {
  createComposerImageModelPicker,
  composerImageModelForRun$,
} from "./composer-image-model.ts";
import { i18n } from "../../i18n/index.ts";
import { createComputerUseGuideSignals } from "../computer-use-setup.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { detach, onRef, Reason } from "../utils.ts";
import { rootSignal$ } from "../root-signal.ts";
import {
  prepareRecentWorkflowUse$,
  recordRecentWorkflowUse$,
} from "./recent-workflows.ts";
import {
  createPendingRemoteAccessSignals,
  threadRemoteAccess$,
} from "../remote-access.ts";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";
import type { DraftSignals, ChatAttachment } from "./chat-draft.ts";
import { createComposerFeedbackModel } from "./chat-feedback.ts";
import { createComposerArtifactSuggestions } from "./composer-artifact-suggestions.ts";
import { createComposerWorkspaceFileSuggestions } from "./composer-workspace-file-suggestions.ts";
import type { Project } from "@okouai/api-contracts/validators/projects";
import type { WorkspaceSkill } from "@okouai/api-contracts/contracts/workspaces";
import { eventDrivenChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import {
  projectSkillsSignal,
  subscribeProjectSkillsRealtime$,
} from "../projects/project-skills.ts";
import { projects$ } from "../projects/projects.ts";
import {
  MAX_MENTION_SUGGESTIONS,
  rankMentionMatches,
  type ChatThreadSuggestionRange,
} from "./chat-thread-suggestion-domain.ts";
import type { ChatRunModelSelection } from "../chat-page/chat-event-state.ts";
import type { ChatEventProjectionSignals } from "../chat-page/chat-event-projection-signals.ts";
import {
  noThreadFollowup,
  type ThreadFollowupSignals,
} from "../chat-page/thread-followup.ts";
import {
  createEditorDocumentSnapshot,
  messageDocumentToDisplayText,
} from "./user-message-document-codec.ts";
import {
  createComposerCreateSignals,
  type ComposerCreateSignals,
} from "./composer-create.ts";
import {
  createWorkflowComposerSignals,
  type WorkflowComposerSignals,
  type WorkflowComposerSubmissionSnapshot,
} from "./tiptap-workflow-composer.ts";
import {
  createComposerConnectorSignals,
  type ComposerConnectorSignals,
} from "./connectors.ts";
import {
  createComposerUiSignals,
  createTemplateRecommendationPreviewCommand,
  type ComposerUiSignalGroups,
} from "./chat-composer.ts";
import { buildComposerAdditionalInfo } from "./composer-additional-info.ts";
import type { ComposerProjectSignals } from "../projects/composer-project.ts";
import {
  createConnectorCompletion,
  createComposerDraftActions,
  createComposerTemplateSelection,
} from "./composer-business-actions.ts";
import {
  createImageAnnotationSignals,
  type ImageAnnotationSignals,
} from "./image-annotation.ts";
import {
  openImageLightbox$,
  openVideoLightbox$,
  type AnnotationImage,
} from "./attachment-chips.ts";

type ComposerEditorSignals = Pick<
  WorkflowComposerSignals,
  | "editor"
  | "setContainerRef$"
  | "focus$"
  | "hasInput$"
  | "insertPromptMarkdown$"
  | "insertUserMessage$"
  | "insertText$"
  | "selectOrAppendText$"
  | "replacePromptText$"
> & {
  readonly singleLineOnMobile: boolean;
  /**
   * The forward dialog reuses the start page's composer signals, so
   * "not docked under a thread" is not enough to identify the start page. Its
   * shell stays compact while the start page's opens taller.
   */
  readonly forwardComposer: boolean;
};

export interface ComposerWorkspaceSkillsContext {
  readonly workspaceId: string;
  readonly skills: readonly WorkspaceSkill[];
}

type ComposerWorkflowEditorSignals = Pick<
  WorkflowComposerSignals,
  "workflows$" | "reloadWorkflows$" | "insertWorkflow$"
> & {
  readonly workspaceSkills$: Computed<
    Promise<ComposerWorkspaceSkillsContext | null>
  >;
};

type ComposerSuggestionSignals = Pick<
  WorkflowComposerSignals,
  | "activeSlashRange$"
  | "activeChatThreadSuggestionRange$"
  | "chatThreadSuggestions$"
  | "selectedSuggestionIndex$"
  | "setSelectedSuggestionIndex$"
  | "previewSuggestionIndex$"
  | "previewSuggestion$"
  | "slashWorkflowsExpanded$"
  | "slashWorkflowsExpandedHeight$"
  | "recentWorkflowIds$"
  | "expandSlashWorkflows$"
  | "slashMenuSide$"
  | "measureSlashMenuSide$"
  | "closeSuggestionMenu$"
  | "setSlashHintMenuRef$"
  | "setMentionHintMenuRef$"
  | "setArtifactMentionHintMenuRef$"
  | "clearSlashRange$"
  | "insertChatThread$"
> & {
  /** A token can own a session before its asynchronous rows are available. */
  readonly sessionActive$: Computed<boolean>;
  readonly chatThreadSuggestionScopeKey$: Computed<string>;
  /**
   * The query's project and chat rows, ranked like the full result, without
   * waiting for the Project's artifacts. The menu shows them while artifact
   * candidates or a directory search are still pending.
   */
  readonly localChatThreadSuggestions$: WorkflowComposerSignals["chatThreadSuggestions$"];
  /** The query's Project artifacts are part of the @ menu's results. */
  readonly artifactMentionsActive$: Computed<boolean>;
  readonly attachSessionKeyDown$: Command<
    (() => void) | undefined,
    [HTMLElement | null, (event: KeyboardEvent) => boolean]
  >;
};

type ComposerTemplateEditorSignals = Pick<
  WorkflowComposerSignals,
  "hasTemplateAttachment$" | "insertTemplate$"
>;

type ComposerModelUiSignals = ComposerUiSignalGroups["model"];
type ComposerTemplateUiSignals = ComposerUiSignalGroups["template"];

export interface ComposerSubmission {
  readonly prompt: string;
  readonly generationTemplate: GenerationTemplateRequest | undefined;
  readonly editorDocument: WorkflowComposerSubmissionSnapshot["editorDocument"];
}

export type ComposerSubmissionAction = "send" | "queue";

export type ComposerPrimaryAction =
  ComposerSubmissionAction | "stop" | "disabled";

export interface ComposerPendingEvent {
  readonly kind: "message" | "automation";
  readonly id: string;
  readonly text: string;
}

interface ComposerDraftSignals extends ReturnType<
  typeof createComposerDraftActions
> {
  readonly load$: Command<Promise<void>, [AbortSignal]>;
  readonly seed$: DraftSignals["seed$"];
  readonly setDraftInput$: Command<void, [string]>;
  readonly attachments$: Computed<ChatAttachment[]>;
  readonly attachmentUploadsReady$: Computed<Promise<boolean>>;
  readonly uploadAttachment$: Command<Promise<void>, [File, AbortSignal]>;
  readonly restoreAttachments$: DraftSignals["restoreAttachments$"];
  readonly removeAttachment$: Command<void, [ChatAttachment]>;
  readonly voiceClipIds$: Computed<readonly string[]>;
  readonly voicePlayer$: Computed<VoicePlayer | null>;
  readonly clearVoiceClips$: Command<void, []>;
  readonly dragOver$: Computed<boolean>;
  readonly setDragOver$: Command<void, [boolean]>;
  readonly composerFileInput$: Computed<HTMLInputElement | null>;
  readonly setComposerFileInput$: Command<
    (() => void) | undefined,
    [HTMLInputElement | null]
  >;
  readonly save$: Command<Promise<void>, [AbortSignal]>;
}

interface ComposerModelSignals extends ComposerModelUiSignals {
  /** New chats offer to keep a chat-only model for future chats. */
  readonly temporaryModelNoticeEnabled: boolean;
  readonly modelSelection$: Computed<Promise<ModelProviderSelection | null>>;
  readonly runningModelSelection$: Computed<
    Promise<ChatRunModelSelection | null>
  >;
  readonly selectedModelOauthAvailable$: Computed<Promise<boolean>>;
  readonly setModelSelection$: Command<
    Promise<void>,
    [ModelProviderSelection | null, AbortSignal]
  >;
  readonly configureSelectedModel$: Command<Promise<void>, [AbortSignal]>;
}

interface ComposerComputerSignals {
  readonly computerUseDownloadDialogOpen$: Computed<boolean>;
  readonly setComputerUseDownloadDialogOpen$: Command<void, [boolean]>;
}

interface ComposerSubmissionSignals extends ReturnType<
  typeof createComposerPrimaryActionSignals
> {
  readonly sending$: Computed<Promise<boolean>>;
  readonly hasCurrentInvocation$: Computed<boolean>;
  /**
   * Sends what the composer currently holds. The second argument is agent-only
   * context for this one send: it reaches the run's prompt through the
   * message's additional_info part and never the text the member reads, which
   * is how a caller states how the run should be carried out without spending
   * the member's own message on instructions addressed to it.
   */
  readonly submitCurrentInput$: Command<
    Promise<boolean>,
    [ComposerPrimaryAction, string | undefined, AbortSignal]
  >;
  readonly activatePrimaryAction$: Command<
    Promise<boolean>,
    [ComposerPrimaryAction, AbortSignal]
  >;
}

interface ComposerQueueSignals {
  readonly pendingEvents$: Computed<Promise<readonly ComposerPendingEvent[]>>;
  readonly removeQueuedMessage$: Command<Promise<void>, [string, AbortSignal]>;
  readonly removeAutomationEvent$: Command<
    Promise<void>,
    [string, AbortSignal]
  >;
}

interface ComposerTemplateSignals
  extends ComposerTemplateEditorSignals, ComposerTemplateUiSignals {
  readonly generationTemplate$: Computed<GenerationTemplateRequest | undefined>;
  readonly setGenerationTemplate$: Command<
    void,
    [GenerationTemplateRequest | undefined]
  >;
  readonly selectTemplateAndSave$: ReturnType<
    typeof createComposerTemplateSelection
  >;
  readonly previewRecommendation$: ReturnType<
    typeof createTemplateRecommendationPreviewCommand
  >;
}

export interface ComposerSignals {
  readonly followup: ThreadFollowupSignals;
  readonly setup$: Command<void, [AbortSignal]>;
  readonly paidToolHints$: Computed<readonly AvailablePaidToolId[]>;
  readonly create: ComposerCreateSignals;
  readonly addMenu: ComposerUiSignalGroups["addMenu"];
  readonly googleDrivePicker: GoogleDrivePickerSignals;
  readonly taskChips: ComposerTaskChipsSignals;
  readonly imageModelPicker: ReturnType<typeof createComposerImageModelPicker>;
  readonly threadId?: string;
  /** Present on a new chat's page composer, which can start it in a Project. */
  readonly project?: ComposerProjectSignals;
  /** The active local-folder Project for this thread or new-chat composer, if any. */
  readonly localProject$: Computed<Project | null>;
  readonly remoteAccess$: ReturnType<typeof threadRemoteAccess$>;
  readonly pendingRemoteAccess: ReturnType<
    typeof createPendingRemoteAccessSignals
  >;
  readonly editor: ComposerEditorSignals;
  readonly voice: ComposerVoiceInputSignals;
  readonly feedback: WorkflowComposerSignals["feedback"];
  readonly workflow: ComposerWorkflowEditorSignals;
  readonly suggestion: ComposerSuggestionSignals;
  readonly connector: ComposerConnectorSignals;
  readonly connectorCompletion: ReturnType<typeof createConnectorCompletion>;
  readonly draft: ComposerDraftSignals;
  readonly model: ComposerModelSignals;
  readonly computer: ComposerComputerSignals;
  readonly submission: ComposerSubmissionSignals;
  readonly queue: ComposerQueueSignals;
  readonly template: ComposerTemplateSignals;
  readonly imageAnnotation: ImageAnnotationSignals;
  /** Previews draft media; images can also be marked up in the lightbox. */
  readonly openAttachmentPreview$: Command<
    void,
    [ChatAttachment, AnnotationImage, AbortSignal]
  >;
  /** Produces a draft image's annotated copy again after it failed. */
  readonly retryAnnotatedCopy$: Command<
    Promise<void>,
    [ChatAttachment, AbortSignal]
  >;
  readonly setLifecycleRef$: Command<
    (() => void) | undefined,
    [HTMLElement | null]
  >;
}

interface CreateComposerSignalsOptions {
  readonly draft: {
    readonly signals: DraftSignals;
    readonly load$: ComposerDraftSignals["load$"];
    readonly save$: ComposerDraftSignals["save$"];
  };
  readonly eventSignals: Pick<
    ChatEventProjectionSignals,
    "sending$" | "hasEvents$" | "queuedEvents$" | "runningModelSelection$"
  >;
  /** A thread composer's recommended follow-up; absent outside a thread. */
  readonly followup?: ThreadFollowupSignals;
  readonly threadId?: string;
  readonly project?: ComposerProjectSignals;
  readonly pendingRemoteAccess?: ReturnType<
    typeof createPendingRemoteAccessSignals
  >;
  readonly voiceDraftTarget: string;
  readonly connector?: ComposerConnectorSignals;
  readonly singleLineOnMobile: boolean;
  readonly forwardComposer: boolean;
  readonly modelSelection$: ComposerModelSignals["modelSelection$"];
  readonly selectedModelOauthAvailable$: ComposerModelSignals["selectedModelOauthAvailable$"];
  readonly setModelSelection$: ComposerModelSignals["setModelSelection$"];
  readonly configureSelectedModel$: ComposerModelSignals["configureSelectedModel$"];
  readonly submitMessage$: Command<
    Promise<boolean>,
    [ComposerSubmissionAction, ComposerSubmission, AbortSignal]
  >;
  readonly cancelRun$: Command<Promise<void>, [AbortSignal]>;
  readonly removeQueuedMessage$: ComposerQueueSignals["removeQueuedMessage$"];
  readonly removeAutomationEvent$: ComposerQueueSignals["removeAutomationEvent$"];
}

function forwardFeedbackPlaceholder(): string {
  return i18n.t(($) => {
    return $.chat.forward.composerPlaceholder;
  });
}

function createComposerFileInputSignals() {
  const internal$ = state<HTMLInputElement | null>(null);
  const composerFileInput$ = computed((get) => {
    return get(internal$);
  });
  const setComposerFileInput$ = onRef(
    command(({ set }, element: HTMLInputElement, signal: AbortSignal) => {
      signal.addEventListener("abort", () => {
        set(internal$, null);
      });
      set(internal$, element);
    }),
  );
  return { composerFileInput$, setComposerFileInput$ };
}

function composerEditorSignals(
  composer: WorkflowComposerSignals,
  options: Pick<
    CreateComposerSignalsOptions,
    "singleLineOnMobile" | "forwardComposer"
  >,
): ComposerEditorSignals {
  return {
    singleLineOnMobile: options.singleLineOnMobile,
    forwardComposer: options.forwardComposer,
    editor: composer.editor,
    setContainerRef$: composer.setContainerRef$,
    focus$: composer.focus$,
    hasInput$: composer.hasInput$,
    insertPromptMarkdown$: composer.insertPromptMarkdown$,
    insertUserMessage$: composer.insertUserMessage$,
    insertText$: composer.insertText$,
    selectOrAppendText$: composer.selectOrAppendText$,
    replacePromptText$: composer.replacePromptText$,
  };
}

function createActiveLocalProjectSignal(
  options: Pick<CreateComposerSignalsOptions, "threadId" | "project">,
): Computed<Project | null> {
  return computed((get): Project | null => {
    const projectId = options.threadId
      ? (get(eventDrivenChatThreads$).find((thread) => {
          return thread.id === options.threadId;
        })?.projectId ?? null)
      : (options.project?.projectId ?? null);
    if (!projectId) {
      return null;
    }
    const project = get(projects$).find((item) => {
      return item.id === projectId;
    });
    if (!project?.connectionId || !project.path) {
      return null;
    }
    return project;
  });
}

function composerWorkflowSignals(
  composer: WorkflowComposerSignals,
  localProject$: Computed<Project | null>,
): ComposerWorkflowEditorSignals {
  const workspaceSkills$ = computed(
    async (get): Promise<ComposerWorkspaceSkillsContext | null> => {
      const project = get(localProject$);
      if (!project) {
        return null;
      }
      const skills = await get(projectSkillsSignal(project.id));
      return {
        workspaceId: project.id,
        skills,
      };
    },
  );
  return {
    workflows$: composer.workflows$,
    workspaceSkills$,
    reloadWorkflows$: composer.reloadWorkflows$,
    insertWorkflow$: composer.insertWorkflow$,
  };
}

function composerSuggestionSignals(
  composer: WorkflowComposerSignals,
  artifacts: ReturnType<typeof createComposerArtifactSuggestions>,
  workspaceFiles: ReturnType<typeof createComposerWorkspaceFileSuggestions>,
): ComposerSuggestionSignals {
  const localChatThreadSuggestions$ = computed(async (get) => {
    const scopeKey = get(artifacts.scopeKey$);
    const range = get(composer.activeChatThreadSuggestionRange$);
    const legacy = await get(composer.chatThreadSuggestions$);
    if (!range) {
      return { ...legacy, scopeKey };
    }
    const fileRows = get(workspaceFiles.rows$);
    return {
      query: range.query,
      scopeKey,
      chatThreads: [
        ...fileRows,
        ...rankMentionMatches(
          legacy.chatThreads,
          range.query,
          MAX_MENTION_SUGGESTIONS,
        ),
      ].slice(0, MAX_MENTION_SUGGESTIONS),
    };
  });
  const chatThreadSuggestions$ = computed(async (get) => {
    const scopeKey = get(artifacts.scopeKey$);
    const range = get(composer.activeChatThreadSuggestionRange$);
    const legacy = await get(composer.chatThreadSuggestions$);
    if (!range) {
      return { ...legacy, scopeKey };
    }
    const fileRows = get(workspaceFiles.rows$);
    const candidates = await get(artifacts.suggestions$);
    return {
      query: range.query,
      scopeKey,
      chatThreads: [
        ...fileRows,
        ...rankMentionMatches(
          [...legacy.chatThreads, ...candidates.rows],
          range.query,
          MAX_MENTION_SUGGESTIONS,
        ),
      ].slice(0, MAX_MENTION_SUGGESTIONS),
      artifactsPending: candidates.pending,
    };
  });
  const sessionActive$ = computed((get) => {
    return (
      get(composer.activeSlashRange$) !== null ||
      get(composer.activeChatThreadSuggestionRange$) !== null
    );
  });
  // The committed session subtree owns this external DOM integration, not
  // the permanent editor mount. Each ref attachment supplies its own committed
  // row closure; cleanup releases exactly that listener without storing it.
  const attachSessionKeyDown$ = command(
    (
      _,
      host: HTMLElement | null,
      handleKeyDown: (event: KeyboardEvent) => boolean,
    ) => {
      if (!host) {
        return;
      }
      const element = composer.editor.view.dom;
      const capture = (event: KeyboardEvent) => {
        if (handleKeyDown(event) || event.defaultPrevented) {
          event.stopPropagation();
        }
      };
      element.addEventListener("keydown", capture, true);
      return () => {
        element.removeEventListener("keydown", capture, true);
      };
    },
  );
  return {
    sessionActive$,
    attachSessionKeyDown$,
    activeSlashRange$: composer.activeSlashRange$,
    activeChatThreadSuggestionRange$: composer.activeChatThreadSuggestionRange$,
    chatThreadSuggestions$,
    localChatThreadSuggestions$,
    artifactMentionsActive$: artifacts.active$,
    chatThreadSuggestionScopeKey$: artifacts.scopeKey$,
    selectedSuggestionIndex$: composer.selectedSuggestionIndex$,
    setSelectedSuggestionIndex$: composer.setSelectedSuggestionIndex$,
    previewSuggestionIndex$: composer.previewSuggestionIndex$,
    previewSuggestion$: composer.previewSuggestion$,
    slashWorkflowsExpanded$: composer.slashWorkflowsExpanded$,
    slashWorkflowsExpandedHeight$: composer.slashWorkflowsExpandedHeight$,
    recentWorkflowIds$: composer.recentWorkflowIds$,
    expandSlashWorkflows$: composer.expandSlashWorkflows$,
    slashMenuSide$: composer.slashMenuSide$,
    measureSlashMenuSide$: composer.measureSlashMenuSide$,
    closeSuggestionMenu$: composer.closeSuggestionMenu$,
    setSlashHintMenuRef$: composer.setSlashHintMenuRef$,
    setMentionHintMenuRef$: composer.setMentionHintMenuRef$,
    setArtifactMentionHintMenuRef$: composer.setArtifactMentionHintMenuRef$,
    clearSlashRange$: composer.clearSlashRange$,
    insertChatThread$: composer.insertChatThread$,
  };
}

function composerTemplateSignals(
  composer: WorkflowComposerSignals,
): ComposerTemplateEditorSignals {
  return {
    hasTemplateAttachment$: composer.hasTemplateAttachment$,
    insertTemplate$: composer.insertTemplate$,
  };
}

function createRemoveQueuedMessage(
  removeQueuedMessage$: CreateComposerSignalsOptions["removeQueuedMessage$"],
  workflowComposer: WorkflowComposerSignals,
): ComposerQueueSignals["removeQueuedMessage$"] {
  return command(
    async ({ set }, eventId: string, signal: AbortSignal): Promise<void> => {
      await set(removeQueuedMessage$, eventId, signal);
      set(workflowComposer.focus$);
    },
  );
}

function composerDraftSignals(
  options: CreateComposerSignalsOptions["draft"],
  fileInput: ReturnType<typeof createComposerFileInputSignals>,
): ComposerDraftSignals {
  const draft = options.signals;
  const voicePlayer$ = computed((get) => {
    const clipIds = get(draft.voiceClipIds$);
    if (clipIds.length === 0) {
      return null;
    }
    return createVoicePlayer(
      clipIds.map((fileId) => {
        return { fileId };
      }),
    );
  });
  return {
    load$: options.load$,
    seed$: draft.seed$,
    setDraftInput$: draft.setInput$,
    attachments$: draft.attachments$,
    attachmentUploadsReady$: draft.attachmentUploadsReady$,
    uploadAttachment$: draft.uploadAttachment$,
    restoreAttachments$: draft.restoreAttachments$,
    ...createComposerDraftActions(draft, options.save$),
    removeAttachment$: draft.removeAttachment$,
    voiceClipIds$: draft.voiceClipIds$,
    voicePlayer$,
    clearVoiceClips$: draft.clearVoiceClips$,
    dragOver$: draft.dragOver$,
    setDragOver$: draft.setDragOver$,
    ...fileInput,
    save$: options.save$,
  };
}

function createComposerVoiceInput(
  options: Pick<CreateComposerSignalsOptions, "draft" | "voiceDraftTarget">,
  workflowComposer: WorkflowComposerSignals,
) {
  const deliverText$ = command(
    async ({ set }, text: string, signal: AbortSignal) => {
      await set(options.draft.load$, signal);
      signal.throwIfAborted();
      set(workflowComposer.insertText$, text);
    },
  );
  return createComposerVoiceInputSignals(
    deliverText$,
    command(async ({ set }, fileId: string, signal: AbortSignal) => {
      await set(options.draft.load$, signal);
      signal.throwIfAborted();
      set(options.draft.signals.appendVoiceClip$, fileId);
      detach(
        set(options.draft.save$, signal),
        Reason.Daemon,
        "save draft after voice clip",
      );
    }),
    workflowComposer.readVoiceContext$,
    options.voiceDraftTarget,
  );
}

function createPaidToolHints(
  create: ComposerCreateSignals,
  draft: DraftSignals,
  composer: WorkflowComposerSignals,
) {
  return computed((get) => {
    const mode = get(create.mode$);
    const tools = new Set<AvailablePaidToolId>();
    if (mode === "image") {
      tools.add("image-generation");
    }
    const selectedTemplate = get(draft.generationTemplate$);
    const templates = get(composer.templateRequests$);
    for (const template of selectedTemplate
      ? [...templates, selectedTemplate]
      : templates) {
      const tool = templatePaidTool(template);
      if (tool) {
        tools.add(tool);
      }
    }
    return [...tools];
  });
}

function composerRemoteAccessSignals(
  options: CreateComposerSignalsOptions,
  connector: ComposerConnectorSignals,
) {
  return {
    remoteAccess$: threadRemoteAccess$(
      options.threadId ?? "",
      connector.resources.openedVersion$,
    ),
    pendingRemoteAccess:
      options.pendingRemoteAccess ?? createPendingRemoteAccessSignals(),
  };
}

function createComposerMentionSources(
  options: CreateComposerSignalsOptions,
  localProject$: Computed<Project | null>,
) {
  const artifacts = createComposerArtifactSuggestions(
    options.threadId,
    options.project?.projectId,
  );
  const workspaceFiles = createComposerWorkspaceFileSuggestions(localProject$);
  const onMentionQueryChange$ = command(
    async (
      { set },
      range: ChatThreadSuggestionRange | null,
      signal: AbortSignal,
    ) => {
      await Promise.all([
        set(artifacts.queryChanged$, range, signal),
        set(workspaceFiles.onRangeChange$, range, signal),
      ]);
    },
  );
  return { artifacts, workspaceFiles, onMentionQueryChange$ };
}

export function createComposerSignals(
  options: CreateComposerSignalsOptions,
): ComposerSignals {
  const eventSignals = createComposerChatEventSignals(options.eventSignals);
  const draft = options.draft.signals;
  const ui = createComposerUiSignals();
  const localProject$ = createActiveLocalProjectSignal(options);
  const mentionSources = createComposerMentionSources(options, localProject$);
  const workflowComposer = createWorkflowComposerSignals(
    draft,
    {
      autoFocus: true,
      onMentionQueryChange$: mentionSources.onMentionQueryChange$,
      ...(options.forwardComposer
        ? { feedbackPlaceholder: forwardFeedbackPlaceholder }
        : {}),
    },
    createComposerFeedbackModel(),
  );
  const create = createComposerCreateSignals(workflowComposer, ui);
  const taskChips = createComposerTaskChipsSignals(
    create,
    {
      insertTemplate$: workflowComposer.insertTemplate$,
      insertPrompt$: workflowComposer.replacePromptText$,
      clearPrompt$: workflowComposer.clearUnchangedPrompt$,
      focusEditor$: workflowComposer.focus$,
      saveDraft$: options.draft.save$,
    },
    workflowComposer.editor,
  );
  const voice = createComposerVoiceInput(options, workflowComposer);
  const submission = createComposerSubmissionSignals(
    options,
    eventSignals,
    workflowComposer,
    { voice, create, taskChips },
  );
  const fileInput = createComposerFileInputSignals();
  const connector =
    options.connector ?? createComposerConnectorSignals(options.threadId);
  const draftSignals = composerDraftSignals(options.draft, fileInput);
  const annotation = createComposerAttachmentAnnotation(draft, draftSignals);
  const completion = createConnectorCompletion(connector, workflowComposer);
  const googleDrivePicker = createGoogleDrivePickerSignals({
    threadId: options.threadId,
    uploadAttachment$: draft.uploadAttachment$,
    saveDraft$: options.draft.save$,
  });
  return {
    threadId: options.threadId,
    localProject$,
    followup: options.followup ?? noThreadFollowup(),
    /** Starts the composer's owner-scoped work under its owner's signal. */
    setup$: command(({ set }, signal: AbortSignal) => {
      set(create.restoreCheckout$, options.forwardComposer);
      set(voice.setup$, signal);
      set(completion.registerConnectHost$, signal);
      if (!options.forwardComposer) {
        set(subscribeProjectSkillsRealtime$, signal);
      }
    }),
    ...composerRemoteAccessSignals(options, connector),
    paidToolHints$: createPaidToolHints(create, draft, workflowComposer),
    create,
    addMenu: ui.addMenu,
    googleDrivePicker,
    taskChips,
    imageModelPicker: createComposerImageModelPicker(taskChips),
    editor: composerEditorSignals(workflowComposer, options),
    voice,
    feedback: workflowComposer.feedback,
    workflow: composerWorkflowSignals(workflowComposer, localProject$),
    suggestion: composerSuggestionSignals(
      workflowComposer,
      mentionSources.artifacts,
      mentionSources.workspaceFiles,
    ),
    connector,
    connectorCompletion: completion,
    draft: draftSignals,
    model: {
      ...ui.model,
      temporaryModelNoticeEnabled: options.threadId === undefined,
      modelSelection$: options.modelSelection$,
      runningModelSelection$: eventSignals.runningModelSelection$,
      selectedModelOauthAvailable$: options.selectedModelOauthAvailable$,
      setModelSelection$: options.setModelSelection$,
      configureSelectedModel$: options.configureSelectedModel$,
    },
    computer: createComputerUseGuideSignals(
      `${options.forwardComposer ? "forward" : "composer"}:${options.threadId ?? "new-chat"}`,
    ),
    submission: {
      ...submission,
      sending$: eventSignals.sending$,
    },
    queue: {
      pendingEvents$: eventSignals.pendingEvents$,
      removeQueuedMessage$: createRemoveQueuedMessage(
        options.removeQueuedMessage$,
        workflowComposer,
      ),
      removeAutomationEvent$: options.removeAutomationEvent$,
    },
    template: {
      previewRecommendation$: createTemplateRecommendationPreviewCommand(
        ui.template,
      ),
      selectTemplateAndSave$: createComposerTemplateSelection(
        taskChips,
        ui.template,
        options.draft.save$,
      ),
      ...composerTemplateSignals(workflowComposer),
      ...ui.template,
      generationTemplate$: draft.generationTemplate$,
      setGenerationTemplate$: draft.setGenerationTemplate$,
    },
    ...annotation,
    setLifecycleRef$: createComposerLifecycleRef(
      taskChips,
      annotation.imageAnnotation,
      draft,
      googleDrivePicker,
    ),
  };
}

/**
 * Own capability geometry, annotation uploads and Picker work while mounted.
 * The annotation editor lives in this subtree; losing it must cancel uploads
 * rather than leave the restored draft permanently pending. Dialog and
 * in-place composers can also disappear without navigating, so their DOM
 * teardown must cancel Picker preparation and selection.
 */
function createComposerLifecycleRef(
  taskChips: ComposerTaskChipsSignals,
  imageAnnotation: ImageAnnotationSignals,
  draft: DraftSignals,
  googleDrivePicker: GoogleDrivePickerSignals,
) {
  return onRef<HTMLElement>(
    command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
      set(taskChips.home.layout.mount$, element, signal);
      detach(set(googleDrivePicker.preload$, signal), Reason.DomCallback);
      signal.addEventListener(
        "abort",
        () => {
          set(googleDrivePicker.close$);
          set(imageAnnotation.closeAnnotationEditor$);
          for (const attachment of get(draft.attachments$)) {
            set(attachment.cancelAnnotationUpload$);
          }
        },
        { once: true },
      );
    }),
  );
}

/**
 * Draft images are previewed in the shared lightbox and marked up in this
 * composer's editor. The marks are committed back to the attachment that is
 * still in the draft under the editor's key.
 */
function createComposerAttachmentAnnotation(
  draft: DraftSignals,
  actions: Pick<ComposerDraftSignals, "confirmAttachmentAnnotations$">,
) {
  const commitAttachmentAnnotations$ = command(
    async (
      { get, set },
      key: string,
      annotations: ImageAnnotation | null,
      signal: AbortSignal,
    ): Promise<void> => {
      const attachment = get(draft.attachments$).find((candidate) => {
        return candidate.key === key;
      });
      if (!attachment) {
        throw new Error("The annotated image is no longer attached");
      }
      await set(
        actions.confirmAttachmentAnnotations$,
        attachment,
        annotations,
        signal,
      );
    },
  );
  const imageAnnotation = createImageAnnotationSignals(
    commitAttachmentAnnotations$,
  );
  const annotateAttachment$ = command(
    ({ get, set }, attachment: ChatAttachment, image: AnnotationImage) => {
      set(imageAnnotation.openAnnotationEditor$, {
        key: attachment.key,
        filename: attachment.filename,
        url: image.url,
        ...(image.preview ? { preview: image.preview } : {}),
        annotations: get(attachment.annotations$),
      });
    },
  );
  const openAttachmentPreview$ = command(
    (
      { set },
      attachment: ChatAttachment,
      image: AnnotationImage,
      signal: AbortSignal,
    ) => {
      // A pending upload is not an artifact yet, so checking it must not take
      // over an open artifact sidebar. An attachment is the user's own input,
      // not a published artifact, so it carries no sharing controls.
      const input = {
        url: image.url,
        filename: attachment.filename,
        contentType: attachment.contentType,
        ...(image.preview ? { preview: image.preview } : {}),
        shareAvailable: false,
        splitViewAvailable: false,
      };
      if (attachment.contentType.startsWith("video/")) {
        set(openVideoLightbox$, input, signal);
        return;
      }
      set(
        openImageLightbox$,
        {
          ...input,
          annotationTarget: { attachment, annotate$: annotateAttachment$ },
        },
        signal,
      );
    },
  );
  /**
   * Produces the copy again for the marks already on the attachment. Attaching
   * no longer waits for the copy, so a failed one is retried from the chip
   * rather than by pressing "Attach marks" again in an editor still open.
   */
  const retryAnnotatedCopy$ = command(
    ({ get, set }, attachment: ChatAttachment, signal: AbortSignal) => {
      return set(
        actions.confirmAttachmentAnnotations$,
        attachment,
        get(attachment.annotations$),
        signal,
      );
    },
  );
  return { imageAnnotation, openAttachmentPreview$, retryAnnotatedCopy$ };
}

/**
 * Automation events fired by a watched chat run carry an agent-run source
 * annotation instead of an automation part, so the document text is the label
 * whenever no workflow annotation survived.
 */
function pendingAutomationEventText(
  userMessage: UserMessageDocument | undefined,
): string {
  const automationPart = userMessage?.parts.find((part) => {
    return part.type === "automation";
  });
  if (automationPart?.type === "automation") {
    return (
      automationPart.automationBrief ?? automationPart.workflowName
    ).trim();
  }
  return (messageDocumentToDisplayText(userMessage) ?? "").trim();
}

function createComposerChatEventSignals(
  events: CreateComposerSignalsOptions["eventSignals"],
) {
  const { hasEvents$, sending$, runningModelSelection$ } = events;
  // The thread owns queue selection and ordering; the composer formats labels.
  const pendingEvents$ = computed(
    (get): Promise<readonly ComposerPendingEvent[]> => {
      return Promise.resolve(
        get(events.queuedEvents$).map((event) => {
          return event.eventType === "input.automation"
            ? {
                kind: "automation" as const,
                id: event.id,
                text: pendingAutomationEventText(event.userMessage),
              }
            : {
                kind: "message" as const,
                id: event.id,
                text: (
                  messageDocumentToDisplayText(event.userMessage) ?? ""
                ).trim(),
              };
        }),
      );
    },
  );
  return {
    sending$,
    runningModelSelection$,
    pendingEvents$,
    hasEvents$,
  };
}

// Reuse the same choices when a thread refresh leaves its actions unchanged.
function composerActionsForRun(
  submit: ComposerSubmissionAction,
  unavailable: "disabled" | "stop",
) {
  const blocked = {
    missingNote: unavailable,
    withoutInput: unavailable,
    withInput: unavailable,
  } as const;
  const withoutAttachments = { ...blocked, withInput: submit } as const;
  const withAttachments = {
    ...withoutAttachments,
    withoutInput: submit,
  } as const;
  return { blocked, withoutAttachments, withAttachments };
}

const idleActions = composerActionsForRun("send", "disabled");
const runningActions = composerActionsForRun("queue", "stop");

function createComposerPrimaryActionSignals(args: {
  readonly options: CreateComposerSignalsOptions;
  readonly eventSignals: ReturnType<typeof createComposerChatEventSignals>;
  readonly workflowComposer: WorkflowComposerSignals;
  readonly voiceState$: ComposerVoiceInputSignals["state$"];
}) {
  const { options, eventSignals, workflowComposer } = args;
  const draft = options.draft.signals;
  const inputState$ = computed((get) => {
    const needsSuggestionNote = get(workflowComposer.feedback.items$).some(
      (item) => {
        return item.suggestionContext && !item.note.trim();
      },
    );
    if (needsSuggestionNote) {
      return "missingNote";
    }
    return get(workflowComposer.hasInput$) ? "withInput" : "withoutInput";
  });

  // Resolve the actions before the next edit so the button and keyboard can
  // select one as soon as the editor changes between empty and nonempty.
  const runActions$ = computed(async (get) => {
    await get(eventSignals.hasEvents$);
    if ((await get(args.voiceState$)).status !== "idle") {
      return idleActions.blocked;
    }
    const uploadsReady = await get(draft.attachmentUploadsReady$);
    const attachments = await get(draft.usableAttachments$);
    const sending = await get(eventSignals.sending$);
    const actions = sending ? runningActions : idleActions;
    if (!uploadsReady) {
      return actions.blocked;
    }
    return attachments.length > 0
      ? actions.withAttachments
      : actions.withoutAttachments;
  });
  const actionsByInput$ = computed((get) => {
    // A chat can start in a just-created Project once the server has it.
    return options.project && get(options.project.pending$)
      ? idleActions.blocked
      : get(runActions$);
  });
  const primaryAction$ = computed(async (get) => {
    const actions = await get(actionsByInput$);
    return actions[get(inputState$)];
  });
  return { actionsByInput$, inputState$, primaryAction$ } as const;
}

/**
 * One message carries one additional_info part, so a caller's context for this
 * send and the composer's own selections are joined into it rather than one
 * replacing the other.
 */
function joinAdditionalInfo(
  ...blocks: readonly (string | undefined)[]
): string | undefined {
  const text = blocks
    .filter((block): block is string => {
      return block !== undefined && block.length > 0;
    })
    .join("\n\n");
  return text.length > 0 ? text : undefined;
}

interface SubmitCurrentInputOptions {
  readonly options: CreateComposerSignalsOptions;
  readonly workflowComposer: WorkflowComposerSignals;
  readonly voice: ComposerVoiceInputSignals;
  readonly create: ComposerCreateSignals;
  readonly taskChips: ComposerTaskChipsSignals;
}

function createSubmitCurrentInput({
  options,
  workflowComposer,
  voice,
  create,
  taskChips,
}: SubmitCurrentInputOptions) {
  const draft = options.draft.signals;
  return command(
    async (
      { get, set },
      action: ComposerPrimaryAction,
      callerAdditionalInfo: string | undefined,
      signal: AbortSignal,
    ): Promise<boolean> => {
      signal.throwIfAborted();
      if (action !== "send" && action !== "queue") {
        return false;
      }
      const menuRevision = get(taskChips.home.menuRevision$);
      if (!(await get(draft.attachmentUploadsReady$))) {
        return false;
      }
      signal.throwIfAborted();
      const voiceState = await get(voice.state$);
      signal.throwIfAborted();
      if (voiceState.status !== "idle") {
        return false;
      }
      const submission = await set(
        workflowComposer.readInputForSubmission$,
        signal,
      );
      signal.throwIfAborted();
      if (
        get(workflowComposer.feedback.items$).some((item) => {
          return item.suggestionContext && !item.note.trim();
        })
      ) {
        return false;
      }
      const visiblePrompt = submission.prompt.trim();
      const voiceClipIds = get(draft.voiceClipIds$);
      const attachments = await get(draft.usableAttachments$);
      signal.throwIfAborted();
      if (
        visiblePrompt.length === 0 &&
        attachments.length === 0 &&
        voiceClipIds.length === 0
      ) {
        return false;
      }
      if (!(await get(draft.attachmentUploadsReady$))) {
        return false;
      }
      signal.throwIfAborted();
      const mode = get(create.mode$);
      const selection = get(taskChips.selection$);
      const imageModel =
        mode === "image" ? await get(composerImageModelForRun$) : undefined;
      signal.throwIfAborted();
      const visualization =
        selection.task === "visualization"
          ? get(taskChips.visualization.preferences$)
          : undefined;
      const composerAdditionalInfo = buildComposerAdditionalInfo(
        mode,
        get(create.presentationSlideCount$),
        visualization,
      );
      const additionalInfo = joinAdditionalInfo(
        callerAdditionalInfo,
        composerAdditionalInfo,
        selection.format
          ? `User-selected presentation format: ${selection.format}`
          : undefined,
      );
      const editorDocument =
        additionalInfo || voiceClipIds.length > 0
          ? createEditorDocumentSnapshot(
              workflowComposer.editor.schema.nodeFromJSON(
                submission.editorDocument.toEditorDocument(),
              ),
              additionalInfo,
              voiceClipIds,
              selection.format,
              imageModel ? imageModelContextPart(imageModel) : undefined,
            )
          : submission.editorDocument;
      const nextSubmission: ComposerSubmission = {
        prompt: visiblePrompt,
        generationTemplate: get(draft.generationTemplate$),
        editorDocument,
      };
      if (!(await set(checkPaidToolForCreation$, mode, signal))) {
        return false;
      }
      signal.throwIfAborted();
      const workflowUse = await set(
        prepareRecentWorkflowUse$,
        visiblePrompt,
        workflowComposer.workflows$,
        signal,
      );
      const recencySignal = get(rootSignal$);
      const submitted = await set(
        options.submitMessage$,
        action,
        nextSubmission,
        signal,
      );
      if (submitted && workflowUse) {
        // The send is already accepted. Optional persistence belongs to the
        // authenticated root, not the composer that navigation may replace.
        detach(
          set(recordRecentWorkflowUse$, workflowUse, recencySignal),
          Reason.Daemon,
          "accepted send workflow recency",
        );
      }
      if (submitted) {
        set(taskChips.clearSubmittedTask$, selection);
        await set(taskChips.home.dismissMenu$, menuRevision, signal);
      }
      return submitted;
    },
  );
}

function createComposerSubmissionSignals(
  options: CreateComposerSignalsOptions,
  eventSignals: ReturnType<typeof createComposerChatEventSignals>,
  workflowComposer: WorkflowComposerSignals,
  {
    voice,
    create,
    taskChips,
  }: {
    voice: ComposerVoiceInputSignals;
    create: ComposerCreateSignals;
    taskChips: ComposerTaskChipsSignals;
  },
) {
  const { state$: voiceState$, owner$ } = voice;
  const invocation$ = state<{
    readonly owner: ComposerVoiceInputOwner;
    readonly action: ComposerPrimaryAction;
  } | null>(null);
  const hasCurrentInvocation$ = computed((get) => {
    const invocation = get(invocation$);
    return invocation !== null && invocation.owner === get(owner$);
  });
  const primaryAction = createComposerPrimaryActionSignals({
    options,
    eventSignals,
    workflowComposer,
    voiceState$,
  });
  const submitInput$ = createSubmitCurrentInput({
    options,
    workflowComposer,
    voice,
    create,
    taskChips,
  });
  const pendingOwner$ = state<{ owner: ComposerVoiceInputOwner | null } | null>(
    null,
  );
  const submitCurrentInput$ = command(
    async (
      { get, set },
      action: ComposerPrimaryAction,
      info: string | undefined,
      signal: AbortSignal,
    ) => {
      const owner = get(owner$);
      if (get(pendingOwner$)?.owner === owner) {
        return false;
      }
      const pending = { owner };
      set(pendingOwner$, pending);
      return await set(submitInput$, action, info, signal).finally(() => {
        if (get(pendingOwner$) === pending) {
          set(pendingOwner$, null);
        }
      });
    },
  );
  const activatePrimaryAction$ = command(
    async (
      { get, set },
      action: ComposerPrimaryAction,
      signal: AbortSignal,
    ): Promise<boolean> => {
      signal.throwIfAborted();
      const owner = get(owner$);
      if (owner) {
        set(invocation$, { owner, action });
      }
      if (action === "stop") {
        await set(options.cancelRun$, signal);
        return true;
      }
      // A member pressing the composer's own button asks for exactly what they
      // typed, so this send adds no context of its own.
      return await set(submitCurrentInput$, action, undefined, signal);
    },
  );

  return {
    hasCurrentInvocation$,
    ...primaryAction,
    submitCurrentInput$,
    activatePrimaryAction$,
  };
}
