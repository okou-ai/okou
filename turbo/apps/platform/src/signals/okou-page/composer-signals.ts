import {
  createArtifactSuggestions,
  createComputerSuggestions,
  createLocalAgentSuggestions,
} from "./composer-chat-thread-suggestions.ts";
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
import {
  beginPendingRootVoiceSend$,
  endPendingRootVoiceSend$,
} from "./root-voice-recording.ts";
import { rootRecordingEnabled$ } from "../external/feature-switch.ts";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import {
  disabledPaidTools$,
  templatePaidTool,
  type AvailablePaidToolId,
} from "./paid-tools.ts";
import { imageModelContextPart } from "@okouai/api-contracts/contracts/image-model-context";
import { composerImageModelForRun$ } from "./composer-image-model.ts";
import {
  createImageModelUpgradeDialogSignals,
  type ImageModelUpgradeDialogSignals,
} from "./image-model-picker.ts";
import { i18n } from "../../i18n/index.ts";
import { createComputerUseGuideSignals } from "../computer-use-setup.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { detach, onRef, Reason } from "../utils.ts";
import { ensurePushSubscription$ } from "../../lib/push-notifications.ts";
import {
  prepareRecentWorkflowUse$,
  recordRecentWorkflowUse$,
} from "./recent-workflows.ts";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";
import type {
  DraftSnapshot,
  DraftSignals,
  ChatAttachment,
} from "./chat-draft.ts";
import { createComposerFeedbackModel } from "./chat-feedback.ts";
import { createComposerWorkspaceFileSuggestions } from "./composer-workspace-file-suggestions.ts";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { composerWorkflows$ } from "./composer-workflows.ts";
import type { ComposerWorkflow } from "@okouai/api-contracts/contracts/workflows";
import type { WorkspaceSkill } from "@okouai/api-contracts/contracts/workspaces";
import { chatThreadsById$ } from "../chat-page/chat-thread-event-sourcing.ts";
import { projectSkills$ } from "../projects/project-skills.ts";
import { projects$, unconfirmedProjectIds$ } from "../projects/projects.ts";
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
  createComposerUiSignals,
  createTemplateRecommendationPreviewCommand,
  type ComposerUiSignalGroups,
} from "./chat-composer.ts";
import { buildComposerAdditionalInfo } from "./composer-additional-info.ts";
import type { ComposerProjectSignals } from "../projects/composer-project.ts";
import {
  createComposerDraftActions,
  createComposerTemplatePreviewConfirmation,
  createComposerTemplateSelection,
} from "./composer-business-actions.ts";
type ComposerEditorSignals = Pick<
  WorkflowComposerSignals,
  | "editor"
  | "socialChips$"
  | "agentChips$"
  | "deviceChips$"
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

interface ComposerWorkspaceSkillsContext {
  readonly workspaceId: string;
  readonly skills: readonly WorkspaceSkill[];
}

type ComposerWorkflowEditorSignals = Pick<
  WorkflowComposerSignals,
  "reloadWorkflows$" | "insertWorkflow$"
> & {
  readonly workflows$: Computed<Promise<readonly ComposerWorkflow[]> | null>;
  readonly workspaceSkills$: Computed<Promise<ComposerWorkspaceSkillsContext | null> | null>;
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
  | "setComputerMentionHintMenuRef$"
  | "clearSlashRange$"
  | "insertSlashText$"
  | "insertChatThread$"
> & {
  /** A token can own a session before its asynchronous rows are available. */
  readonly sessionActive$: Computed<boolean>;
  readonly artifacts$: ReturnType<typeof createArtifactSuggestions>;
  readonly computers$: ReturnType<typeof createComputerSuggestions>;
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
  readonly snapshot: DraftSnapshot;
  readonly prompt: string;
  readonly editorDocument: WorkflowComposerSubmissionSnapshot["editorDocument"];
}

export type ComposerSubmissionAction = "send" | "queue";

export type ComposerPrimaryAction =
  ComposerSubmissionAction | "stop" | "disabled";

export interface ComposerPendingEvent {
  readonly id: string;
  readonly text: string;
}

interface ComposerDraftSignals extends ReturnType<
  typeof createComposerDraftActions
> {
  readonly load$: Command<Promise<void>, [AbortSignal]>;
  readonly seed$: DraftSignals["seed$"];
  readonly readSnapshot$: DraftSignals["readSnapshot$"];
  readonly matchesSnapshot$: DraftSignals["matchesSnapshot$"];
  readonly setDraftInput$: Command<void, [string]>;
  readonly attachments$: Computed<ChatAttachment[]>;
  readonly usableAttachments$: DraftSignals["usableAttachments$"];
  readonly uploadAttachment$: Command<Promise<void>, [File, AbortSignal]>;
  readonly restoreAttachments$: DraftSignals["restoreAttachments$"];
  readonly quotedMedia$: DraftSignals["quotedMedia$"];
  readonly voiceClipIds$: Computed<readonly string[]>;
  readonly voicePlayer$: Computed<VoicePlayer | null>;
  readonly dragOver$: Computed<boolean>;
  readonly setDragOver$: Command<void, [boolean]>;
  readonly openFilePicker$: Command<void, []>;
  readonly save$: Command<Promise<void>, [AbortSignal]>;
}

interface ComposerModelSignals extends ComposerModelUiSignals {
  /** New chats offer to keep a chat-only model for future chats. */
  readonly temporaryModelNoticeEnabled: boolean;
  readonly modelSelection$: Computed<Promise<ModelProviderSelection | null>>;
  readonly runningModelSelection$: Computed<ChatRunModelSelection | null>;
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
  readonly sending$: Computed<boolean>;
  readonly currentInvocation$: Computed<ComposerPrimaryAction | null>;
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
  readonly sendRecording$: Command<Promise<void>, [AbortSignal, AbortSignal]>;
  readonly activatePrimaryAction$: Command<
    Promise<boolean>,
    [ComposerPrimaryAction, AbortSignal]
  >;
}

interface ComposerQueueSignals {
  readonly pendingEvents$: Computed<Promise<readonly ComposerPendingEvent[]>>;
  readonly removeAutomationEvent$: Command<
    Promise<void>,
    [string, AbortSignal]
  >;
}

interface ComposerTemplateSignals
  extends
    ComposerTemplateEditorSignals,
    ComposerTemplateUiSignals,
    ReturnType<typeof createComposerTemplatePreviewConfirmation> {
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
  readonly blockedPaidTools$: Computed<Promise<readonly AvailablePaidToolId[]>>;
  readonly create: ComposerCreateSignals;
  readonly addMenu: ComposerUiSignalGroups["addMenu"];
  readonly googleDrivePicker: GoogleDrivePickerSignals;
  readonly taskChips: ComposerTaskChipsSignals;
  readonly imageModelUpgrade: ImageModelUpgradeDialogSignals;
  readonly threadId?: string;
  readonly threadPinned$: Computed<boolean>;
  /** Present on a new chat's page composer, which can start it in a Project. */
  readonly project?: ComposerProjectSignals;
  readonly activeProject$: Computed<Project | null>;
  readonly editor: ComposerEditorSignals;
  readonly voice: ComposerVoiceInputSignals;
  readonly feedback: WorkflowComposerSignals["feedback"];
  readonly workflow: ComposerWorkflowEditorSignals;
  readonly suggestion: ComposerSuggestionSignals;
  readonly draft: ComposerDraftSignals;
  readonly model: ComposerModelSignals;
  readonly computer: ComposerComputerSignals;
  readonly submission: ComposerSubmissionSignals;
  readonly queue: ComposerQueueSignals;
  readonly template: ComposerTemplateSignals;
  readonly setLifecycleRef$: Command<
    (() => void) | undefined,
    [HTMLElement | null]
  >;
}

interface CreateComposerSignalsOptions {
  readonly draft: {
    readonly signals: DraftSignals;
    readonly load$: ComposerDraftSignals["load$"];
    readonly hasUnsavedChanges$: Computed<boolean> | undefined;
    readonly save$: ComposerDraftSignals["save$"];
  };
  readonly eventSignals: Pick<
    ChatEventProjectionSignals,
    "sending$" | "queuedEvents$" | "runningModelSelection$"
  >;
  /** A thread composer's recommended follow-up; absent outside a thread. */
  readonly followup?: ThreadFollowupSignals;
  readonly threadId?: string;
  readonly project?: ComposerProjectSignals;
  readonly voiceDraftTarget: string;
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
  readonly removeAutomationEvent$: ComposerQueueSignals["removeAutomationEvent$"];
}

function forwardFeedbackPlaceholder(): string {
  return i18n.t(($) => {
    return $.chat.forward.composerPlaceholder;
  });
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
    socialChips$: composer.socialChips$,
    deviceChips$: composer.deviceChips$,
    agentChips$: composer.agentChips$,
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

function createActiveProjectSignal(
  options: Pick<CreateComposerSignalsOptions, "threadId" | "project">,
): Computed<Project | null> {
  return computed((get): Project | null => {
    let projectId: string | null;
    if (options.threadId) {
      const thread = get(chatThreadsById$).get(options.threadId);
      projectId = thread ? get(thread.projectId$) : null;
    } else {
      projectId = options.project?.projectId ?? null;
    }
    if (!projectId) {
      return null;
    }
    const project = get(projects$).find((item) => {
      return item.id === projectId;
    });
    return project ?? null;
  });
}

function composerWorkflowSignals(
  composer: WorkflowComposerSignals,
  localProject$: Computed<Project | null>,
): ComposerWorkflowEditorSignals {
  const slashActive$ = computed((get) => {
    return get(composer.activeSlashRange$) !== null;
  });
  const workspaceSkills$ = computed(
    async (get): Promise<ComposerWorkspaceSkillsContext | null> => {
      const project = get(localProject$);
      if (!project || get(unconfirmedProjectIds$).has(project.id)) {
        return null;
      }
      const skills = await get(projectSkills$)(project.id);
      return {
        workspaceId: project.id,
        skills,
      };
    },
  );
  return {
    // The @ menu shares the suggestion session, but neither slash resource.
    workflows$: computed((get) => {
      return get(slashActive$) ? get(composerWorkflows$) : null;
    }),
    workspaceSkills$: computed((get) => {
      return get(slashActive$) ? get(workspaceSkills$) : null;
    }),
    reloadWorkflows$: composer.reloadWorkflows$,
    insertWorkflow$: composer.insertWorkflow$,
  };
}

function composerSuggestionSignals(
  composer: WorkflowComposerSignals,
  workspaceFiles: ReturnType<typeof createComposerWorkspaceFileSuggestions>,
  activeProject$: Computed<Project | null>,
  threadId: string | undefined,
): ComposerSuggestionSignals {
  const agents$ = createLocalAgentSuggestions(
    composer.activeChatThreadSuggestionRange$,
  );
  const computers$ = createComputerSuggestions(
    composer.activeChatThreadSuggestionRange$,
  );
  const chatThreadSuggestions$ = computed((get) => {
    const result = get(composer.chatThreadSuggestions$);
    return result.query === null
      ? result
      : { ...result, files: get(workspaceFiles.rows$), agents: get(agents$) };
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
    computers$,
    artifacts$: createArtifactSuggestions(
      composer.activeChatThreadSuggestionRange$,
      activeProject$,
      threadId,
    ),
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
    setComputerMentionHintMenuRef$: composer.setComputerMentionHintMenuRef$,
    clearSlashRange$: composer.clearSlashRange$,
    insertSlashText$: composer.insertSlashText$,
    insertChatThread$: composer.insertChatThread$,
  };
}

function composerTemplateSignals(
  composer: WorkflowComposerSignals,
  taskChips: ComposerTaskChipsSignals,
  template: ComposerUiSignalGroups["template"],
  saveDraft$: Command<Promise<void>, [AbortSignal]>,
): ComposerTemplateSignals {
  const selectTemplateAndSave$ = createComposerTemplateSelection(
    taskChips,
    template,
    saveDraft$,
  );
  return {
    previewRecommendation$:
      createTemplateRecommendationPreviewCommand(template),
    selectTemplateAndSave$,
    ...createComposerTemplatePreviewConfirmation({
      editor: composer.editor,
      taskChips,
      templates: template,
      selectTemplateAndSave$,
    }),
    hasTemplateAttachment$: composer.hasTemplateAttachment$,
    insertTemplate$: composer.insertTemplate$,
    ...template,
  };
}

function composerDraftSignals(
  editor: WorkflowComposerSignals,
  options: CreateComposerSignalsOptions["draft"],
  openFilePicker$: Command<void, []>,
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
    readSnapshot$: draft.readSnapshot$,
    matchesSnapshot$: draft.matchesSnapshot$,
    setDraftInput$: draft.setInput$,
    attachments$: draft.attachments$,
    usableAttachments$: draft.usableAttachments$,
    uploadAttachment$: draft.uploadAttachment$,
    restoreAttachments$: draft.restoreAttachments$,
    quotedMedia$: draft.quotedMedia$,
    ...createComposerDraftActions(draft, editor, options.save$),
    voiceClipIds$: draft.voiceClipIds$,
    voicePlayer$,
    dragOver$: draft.dragOver$,
    setDragOver$: draft.setDragOver$,
    openFilePicker$,
    save$: options.save$,
  };
}

function createComposerVoiceInput(
  options: Pick<
    CreateComposerSignalsOptions,
    "draft" | "voiceDraftTarget" | "threadId"
  >,
  focusEditor$: Command<void, []>,
) {
  return createComposerVoiceInputSignals(
    command(
      async ({ set }, fileIds: readonly string[], signal: AbortSignal) => {
        await set(options.draft.load$, signal);
        signal.throwIfAborted();
        set(options.draft.signals.appendVoiceClips$, fileIds);
        detach(
          set(options.draft.save$, signal),
          Reason.Daemon,
          "save draft after voice clip",
        );
      },
    ),
    options.voiceDraftTarget,
    { threadId: options.threadId, focusEditor$ },
  );
}

function createBlockedPaidTools(
  create: ComposerCreateSignals,
  composer: WorkflowComposerSignals,
) {
  return computed(async (get) => {
    const mode = get(create.mode$);
    const tools = new Set<AvailablePaidToolId>();
    if (mode === "image") {
      tools.add("image-generation");
    }
    for (const template of get(composer.templateRequests$)) {
      const tool = templatePaidTool(template);
      if (tool) {
        tools.add(tool);
      }
    }
    if (tools.size === 0) {
      return [];
    }
    const disabled = await get(disabledPaidTools$);
    return [...tools].filter((tool) => {
      return disabled.includes(tool);
    });
  });
}

export function createComposerSignals(
  options: CreateComposerSignalsOptions,
): ComposerSignals {
  const eventSignals = createComposerChatEventSignals(options.eventSignals);
  const draft = options.draft.signals;
  const ui = createComposerUiSignals();
  const activeProject$ = createActiveProjectSignal(options);
  const localProject$ = computed((get) => {
    const project = get(activeProject$);
    return project?.deviceId && project.path ? project : null;
  });
  const workspaceFiles = createComposerWorkspaceFileSuggestions(localProject$);
  const workflowComposer = createWorkflowComposerSignals(
    draft,
    {
      autoFocus: true,
      onMentionQueryChange$: workspaceFiles.onRangeChange$,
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
    options.threadId
      ? "empty_thread"
      : options.project?.projectId
        ? "project"
        : "home",
  );
  const voice = createComposerVoiceInput(options, workflowComposer.focus$);
  const submission = createComposerSubmissionSignals(
    options,
    eventSignals,
    workflowComposer,
    { voice, create, taskChips },
  );
  const googleDrivePicker = createGoogleDrivePickerSignals({
    threadId: options.threadId,
    uploadAttachment$: draft.uploadAttachment$,
    saveDraft$: options.draft.save$,
  });
  const lifecycle = createComposerLifecycleRef({
    taskChips,
    googleDrivePicker,
    options,
    submission,
    voice,
  });
  const draftSignals = composerDraftSignals(
    workflowComposer,
    options.draft,
    lifecycle.openFilePicker$,
  );
  const threadPinned$ = computed((get): boolean => {
    if (options.threadId === undefined) {
      return false;
    }
    const thread = get(chatThreadsById$).get(options.threadId);
    return thread ? get(thread.pinned$) : false;
  });
  return {
    threadId: options.threadId,
    threadPinned$,
    activeProject$,
    followup: options.followup ?? noThreadFollowup(),
    /** Starts the composer's owner-scoped work under its owner's signal. */
    setup$: command(({ set }, signal: AbortSignal) => {
      set(create.restoreCheckout$, options.forwardComposer);
      set(voice.setup$, signal);
      set(taskChips.home.setupHolidayCards$, signal);
    }),
    blockedPaidTools$: createBlockedPaidTools(create, workflowComposer),
    create,
    addMenu: ui.addMenu,
    googleDrivePicker,
    taskChips,
    imageModelUpgrade: createImageModelUpgradeDialogSignals(),
    editor: composerEditorSignals(workflowComposer, options),
    voice,
    feedback: workflowComposer.feedback,
    workflow: composerWorkflowSignals(workflowComposer, localProject$),
    suggestion: composerSuggestionSignals(
      workflowComposer,
      workspaceFiles,
      activeProject$,
      options.threadId,
    ),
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
      removeAutomationEvent$: options.removeAutomationEvent$,
    },
    template: composerTemplateSignals(
      workflowComposer,
      taskChips,
      ui.template,
      options.draft.save$,
    ),
    setLifecycleRef$: lifecycle.setLifecycleRef$,
  };
}

function createComposerLifecycleRef({
  taskChips,
  googleDrivePicker,
  options,
  submission,
  voice,
}: {
  taskChips: ComposerTaskChipsSignals;
  googleDrivePicker: GoogleDrivePickerSignals;
  options: CreateComposerSignalsOptions;
  submission: Pick<ComposerSubmissionSignals, "currentInvocation$">;
  voice: ComposerVoiceInputSignals;
}) {
  const idle$ = command(async ({ get }, signal: AbortSignal) => {
    const recording = await get(voice.state$);
    signal.throwIfAborted();
    const { signals, hasUnsavedChanges$ } = options.draft;
    return (
      !get(options.eventSignals.sending$) &&
      !get(submission.currentInvocation$) &&
      !!hasUnsavedChanges$ &&
      !get(hasUnsavedChanges$) &&
      get(signals.attachments$).length === 0 &&
      get(signals.voiceClipIds$).length === 0 &&
      get(signals.quotedMedia$).length === 0 &&
      !get(voice.invocation$)?.active &&
      recording.status === "idle"
    );
  });
  let root: HTMLElement | null = null;
  const setLifecycleRef$ = onRef<HTMLElement>(
    command(({ set }, element: HTMLElement, signal: AbortSignal) => {
      root = element;
      set(taskChips.home.layout.mount$, element, signal);
      const unregister = window.okouDesktop?.onRefreshCheck(() => {
        return set(idle$, signal);
      });
      signal.addEventListener(
        "abort",
        () => {
          unregister?.();
          if (root === element) {
            root = null;
          }
          set(googleDrivePicker.close$);
        },
        { once: true },
      );
    }),
  );
  const openFilePicker$ = command(() => {
    root
      ?.querySelector<HTMLInputElement>(
        'input[type="file"][data-composer-file-input]',
      )
      ?.showPicker();
  });
  return { setLifecycleRef$, openFilePicker$ };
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
  const { sending$, runningModelSelection$ } = events;
  // The thread owns queue selection and ordering; the composer formats labels.
  const pendingEvents$ = computed(
    (get): Promise<readonly ComposerPendingEvent[]> => {
      return Promise.resolve(
        get(events.queuedEvents$).map((event) => {
          return {
            id: event.id,
            text: pendingAutomationEventText(event.userMessage),
          };
        }),
      );
    },
  );
  return {
    sending$,
    runningModelSelection$,
    pendingEvents$,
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
    return get(workflowComposer.hasInput$) || get(draft.quotedMedia$).length > 0
      ? "withInput"
      : "withoutInput";
  });

  // Resolve the actions before the next edit so the button and keyboard can
  // select one as soon as the editor changes between empty and nonempty.
  const runActions$ = computed(async (get) => {
    if ((await get(args.voiceState$)).status !== "idle") {
      return idleActions.blocked;
    }
    const attachments = await get(draft.usableAttachments$);
    const sending = get(eventSignals.sending$);
    const actions = sending ? runningActions : idleActions;
    if (attachments === null) {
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
  readonly inputState$: ComposerSubmissionSignals["inputState$"];
  readonly options: CreateComposerSignalsOptions;
  readonly workflowComposer: WorkflowComposerSignals;
  readonly voice: ComposerVoiceInputSignals;
  readonly create: ComposerCreateSignals;
  readonly taskChips: ComposerTaskChipsSignals;
}

function createSubmitCurrentInput({
  inputState$,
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
      const input = get(inputState$);
      if (input === "missingNote") {
        return false;
      }
      const visiblePrompt = submission.prompt.trim();
      const snapshot = set(draft.readSnapshot$);
      const { voiceClipIds } = snapshot;
      const attachments = await get(draft.usableAttachments$);
      signal.throwIfAborted();
      if (
        attachments === null ||
        (input === "withoutInput" && attachments.length === 0)
      ) {
        return false;
      }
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
        selection.slides,
        visualization,
        selection.imageSize,
      );
      const presentationFormatLockedToHtml = await get(
        create.presentationFormatLockedToHtml$,
      );
      signal.throwIfAborted();
      const effectivePresentationFormat = presentationFormatLockedToHtml
        ? null
        : selection.format;
      const additionalInfo = joinAdditionalInfo(
        callerAdditionalInfo,
        composerAdditionalInfo,
        effectivePresentationFormat
          ? `User-selected presentation format: ${effectivePresentationFormat}`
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
              effectivePresentationFormat,
              imageModel ? imageModelContextPart(imageModel) : undefined,
            )
          : submission.editorDocument;
      const nextSubmission: ComposerSubmission = {
        snapshot,
        prompt: visiblePrompt,
        editorDocument,
      };
      const workflowUse = await set(
        prepareRecentWorkflowUse$,
        visiblePrompt,
        composerWorkflows$,
        signal,
      );
      const submitted = await set(
        options.submitMessage$,
        action,
        nextSubmission,
        signal,
      );
      if (submitted && workflowUse) {
        // Button, keyboard and template submissions already carry the app root.
        // Keep that same owner after navigation replaces the sending editor.
        detach(
          set(recordRecentWorkflowUse$, workflowUse, signal),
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

function containsRecording(draft: readonly string[], clips: readonly string[]) {
  return clips.every((id, index) => {
    return draft[draft.length - clips.length + index] === id;
  });
}

function createSendRecordingCommand({
  options,
  voice,
  primaryAction,
  activatePrimaryAction$,
}: {
  readonly options: CreateComposerSignalsOptions;
  readonly voice: ComposerVoiceInputSignals;
  readonly primaryAction: ReturnType<typeof createComposerPrimaryActionSignals>;
  readonly activatePrimaryAction$: ComposerSubmissionSignals["activatePrimaryAction$"];
}) {
  return command(
    async ({ get, set }, viewSignal: AbortSignal, rootSignal: AbortSignal) => {
      if (get(rootRecordingEnabled$)) {
        rootSignal.throwIfAborted();
        const pending = set(
          beginPendingRootVoiceSend$,
          options.voiceDraftTarget,
        );
        if (!pending) {
          return;
        }
        const run = async () => {
          // An empty recording must never send the text already in the editor.
          const result = await set(voice.run$, "finish-voice", rootSignal);
          if (result?.status !== "delivered") {
            return;
          }
          const [action, modelAvailable] = await Promise.all([
            get(primaryAction.primaryAction$),
            get(options.selectedModelOauthAvailable$),
          ]);
          rootSignal.throwIfAborted();
          const draft = get(options.draft.signals.voiceClipIds$);
          if (
            !modelAvailable ||
            !containsRecording(draft, result.clipIds) ||
            (action !== "send" && action !== "queue")
          ) {
            return;
          }
          await set(activatePrimaryAction$, action, rootSignal);
        };
        await run().finally(() => {
          set(endPendingRootVoiceSend$, pending);
        });
        return;
      }
      const owner = get(voice.owner$);
      if (!owner) {
        return;
      }
      // An empty recording must never send the text already in the editor.
      const result = await set(voice.run$, "finish-voice", viewSignal);
      if (result?.status !== "delivered") {
        return;
      }
      // The recording must leave the tray before the normal composer can send.
      const [action, modelAvailable] = await Promise.all([
        get(primaryAction.primaryAction$),
        get(options.selectedModelOauthAvailable$),
      ]);
      viewSignal.throwIfAborted();
      const draft = get(options.draft.signals.voiceClipIds$);
      if (
        get(voice.owner$) !== owner ||
        !modelAvailable ||
        !containsRecording(draft, result.clipIds) ||
        (action !== "send" && action !== "queue")
      ) {
        return;
      }
      // Sending a new chat navigates away from its composer.
      await set(activatePrimaryAction$, action, rootSignal);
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
  // Stop can overlap a submission. Finishing either must not release the other.
  const pendingSubmission$ = state<{
    readonly owner: ComposerVoiceInputOwner | null;
    readonly action: ComposerPrimaryAction;
  } | null>(null);
  const pendingStop$ = state<{ owner: ComposerVoiceInputOwner | null } | null>(
    null,
  );
  const currentInvocation$ = computed((get) => {
    const owner = get(owner$);
    if (get(pendingStop$)?.owner === owner) {
      return "stop";
    }
    const submission = get(pendingSubmission$);
    return submission?.owner === owner ? submission.action : null;
  });
  const primaryAction = createComposerPrimaryActionSignals({
    options,
    eventSignals,
    workflowComposer,
    voiceState$,
  });
  const submitInput$ = createSubmitCurrentInput({
    inputState$: primaryAction.inputState$,
    options,
    workflowComposer,
    voice,
    create,
    taskChips,
  });
  const submitCurrentInput$ = command(
    async (
      { get, set },
      action: ComposerPrimaryAction,
      info: string | undefined,
      signal: AbortSignal,
    ) => {
      const owner = get(owner$);
      if (get(pendingSubmission$)?.owner === owner) {
        return false;
      }
      const pending = { owner, action };
      set(pendingSubmission$, pending);
      return await set(submitInput$, action, info, signal).finally(() => {
        if (get(pendingSubmission$) === pending) {
          set(pendingSubmission$, null);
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
      if (action === "stop") {
        const pending = { owner: get(owner$) };
        set(pendingStop$, pending);
        await set(options.cancelRun$, signal).finally(() => {
          if (get(pendingStop$) === pending) {
            set(pendingStop$, null);
          }
        });
        signal.throwIfAborted();
        return true;
      }
      // Start within the user gesture. Notification permission is optional
      // and must never hold up a send, including when its prompt stays open.
      if (action === "send") {
        detach(
          set(ensurePushSubscription$, signal),
          Reason.Daemon,
          "register push on send",
        );
      }
      // A member pressing the composer's own button asks for exactly what they
      // typed, so this send adds no context of its own.
      return await set(submitCurrentInput$, action, undefined, signal);
    },
  );

  const sendRecording$ = createSendRecordingCommand({
    options,
    voice,
    primaryAction,
    activatePrimaryAction$,
  });

  return {
    sendRecording$,
    currentInvocation$,
    ...primaryAction,
    submitCurrentInput$,
    activatePrimaryAction$,
  };
}
