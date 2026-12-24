import { reloadThreadGit$ } from "../projects/project-git.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { panelCollapsed$ } from "./panel-location.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-pane-state.ts";
import { gmailTriggerLink } from "@okouai/api-contracts/validators/gmail-trigger";
import { createGmailTriggerRegistry } from "./gmail-trigger.ts";
import {
  gmailAttachmentRequest,
  isGmailRunFile,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { createAgentActivity } from "./run-activity.ts";
import { isChatRunReference } from "@okouai/api-contracts/contracts/chat-run-reference";
import type { ChatOptionsSelection } from "@okouai/api-contracts/validators/chat-options";
import { userMessageDocumentSchema } from "@okouai/api-contracts/validators/chat-threads";
import { startsWithWorkflowRecap } from "@okouai/api-contracts/validators/workflow-recap";
import { createMessageArtifactDetails } from "./chat-artifact-preview.ts";
import { readSuggestionContext } from "@okouai/api-contracts/contracts/suggestion-context";
import {
  isAutoSelectedModel,
  sameSelectedModel,
} from "@okouai/core/auto-run-model";
import { isChatRunTerminalEventType } from "@okouai/api-contracts/contracts/chat-events";
import type {
  ChatThreadDraft,
  UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { createVoicePlayer } from "./voice-player.ts";
import { i18n } from "../../i18n/index.ts";
import { createChatResourceSignals } from "./chat-resources.ts";
import { createChatResponseFeedbackSignals } from "./chat-response-feedback.ts";

import { createThreadResourceCatalog } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { createChatRelationSignals } from "./chat-relations.ts";
import {
  createDraftSignals,
  type DraftSignals,
} from "../okou-page/chat-draft.ts";
import { debounceCommand, detach, Reason, settle } from "../utils.ts";
import type { ChatEvent } from "./chat-event-types.ts";
import { createChatComposerLayoutOnRef } from "./chat-layout.ts";
import { createChatRunUsageSignals } from "./chat-run-usage.ts";
import {
  createTranscriptPages,
  createTranscriptWindow,
} from "./chat-transcript-pages.ts";
import { modelSelectionFromUserMessage } from "./run-model-changes.ts";
import { createChatThreadRows } from "./chat-thread-rows.ts";
import { createThreadDraftLoad } from "./chat-thread-draft.ts";
import {
  createChatThreadScrollSignals,
  createThreadScrollPositionSignals,
  type ChatThreadScrollSignals,
  type ThreadScrollPosition,
} from "./chat-thread-scroll.ts";

import { prepareUserMessageFromDraft$ } from "./resolve-draft-attachments.ts";
import { createSessionOutputStreamSignals } from "./session-output-stream.ts";
import { createThreadImageNavigationSignals } from "./event-image-navigation.ts";

import type {
  SemanticChatGroups as GenericSemanticChatGroups,
  SemanticChatEventState,
} from "@okouai/api-contracts/contracts/chat-event-semantics";
import type { Root } from "hast";
import {
  markdownCardKey,
  parseMarkdownTree,
} from "../../lib/markdown/pipeline.ts";
import {
  embedMarkdownHtmlPreviews,
  type MarkdownHtmlPreviewSignals,
} from "../markdown-html-preview.ts";
import { createPlainMarkdownTree } from "../../lib/markdown/plain-markdown.ts";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { findUserModel, userModels$ } from "../external/user-models.ts";
import {
  createImageLoadRegistry,
  embedImageLoadSignals,
  type ImageLoadRegistry,
} from "../image-load.ts";
import { locale$ } from "../locale.ts";
import { monthDayTimeFormat$ } from "../locale-formatters.ts";
import { logger } from "../log.ts";
import {
  createMermaidDiagramRegistry,
  embedMermaidSignals,
  type MermaidDiagramRegistry,
} from "../mermaid-diagram.ts";
import { diagramPreview } from "./diagram-attachment.ts";
import { openDiagramLightbox$ } from "../okou-page/attachment-chips.ts";
import {
  writeChatMessageToClipboard,
  type ChatClipboardPayload,
} from "../okou-page/clipboard.ts";
import {
  createComposerSignals,
  type ComposerSignals,
  type ComposerSubmission,
  type ComposerSubmissionAction,
} from "../okou-page/composer-signals.ts";
import { isServiceTierAvailableForSelection } from "../okou-page/model-default-selection.ts";
import { createPersonalModelProviderAuthSignals } from "../okou-page/personal-model-provider-auth.ts";
import { reloadMountedComposerWorkflows$ } from "../okou-page/tiptap-workflow-composer.ts";

import { trimUserMessageForSend } from "../okou-page/user-message-document-codec.ts";
import { parseComposerVisualizationPreferences } from "../okou-page/composer-additional-info.ts";
import {
  createArtifactCardSignalsRegistry,
  type ArtifactCardSignalsRegistry,
} from "./artifact-card-signals.ts";
import { createAssistantErrorRecoverySignals } from "./assistant-error-recovery.ts";
import { createBankingCardSignalsRegistry } from "./banking-action-block.ts";
import { createBrowserSessionSignals } from "./browser-session-block.ts";

import { createBrowserUserActionCardSignalsRegistry } from "./browser-user-action-block.ts";
import {
  readOptionsAnswer,
  readOptionsSelection,
  readQuestionAnswer,
} from "./chat-question-answer.ts";
import {
  createElicitationActionCardSignalsRegistry,
  type ElicitationActionDescriptor,
} from "./elicitation-action-block.ts";
import {
  createOptionsActionCardSignalsRegistry,
  type OptionsSelectionReceipts,
} from "./options-action-block.ts";
import type { CardInputReceipts, CardReceipt } from "./action-callback.ts";
import type { ChatActionContext } from "./chat-action-context.ts";
import { createChatConversationLocatorSignals } from "./chat-conversation-locator.ts";
import {
  chatEventTreeContent,
  planChatEventBody,
  isTransientOutputMessage,
} from "./chat-event-body-blocks.ts";
import {
  registerChatEventChangeHandler$,
  type ChatEventChangeHandler,
} from "./chat-event-change-registry.ts";
import { replyTurnKey } from "./chat-event-group-keys.ts";
import {
  createChatEventSignals,
  type ChatEventSignals,
} from "./chat-event-signals.ts";
import type { RunIndicatorState } from "@okouai/api-contracts/contracts/chat-run-state";
import type {
  ChatEventGroup,
  EnrichedChatEvent,
  UserMessageRenderDocument,
  UserMessageRenderPart,
} from "./chat-event.ts";
import type {
  ChatForwardComposerState,
  ChatForwardContext,
  ChatForwardTarget,
} from "./chat-forward.ts";
import type {
  ChatPanelSignals,
  MessageListSignals,
  ThinkingIndicators,
} from "./chat-panel-signals.ts";
import { isCancelledRunEvent } from "./chat-run-lifecycle.ts";
import { createChatThreadContainerSignals } from "./chat-thread-container.ts";
import {
  optimisticChatThreadCreateUnsettled,
  threadMeta,
  type ThreadMeta,
} from "./chat-thread-event-sourcing.ts";
import {
  createChatThreadFeedbackSignals,
  type ChatForwardComposerFactory,
} from "./chat-thread-feedback.ts";
import { createForwardChatComposerSignals } from "../okou-page/workspace-composer-signals.ts";
import { markChatThreadRead$ } from "./chat-thread-mark-read.ts";
import { createChatThreadPinSignals } from "./chat-thread-pin.ts";
import {
  createDraftSync,
  createRemoteChatThreadDraft,
  patchChatThreadModelSelection$,
  subscribeChatThreadRealtime$,
} from "./chat-thread-remote-signals.ts";
import { createChatThreadSharingSignals } from "./chat-thread-sharing.ts";
import { getChatThreadTitleParts } from "./chat-thread-title.ts";
import { compareCreatedAt } from "./compare-created-at.ts";
import { createBrowserAuthorizationCardSignalsRegistry } from "./browser-authorization-block.ts";
import { createConnectorAccountActionCardSignalsRegistry } from "./connector-account-action-block.ts";
import { createRemoteDeviceApprovalRegistry } from "./remote-device-approval-block.ts";
import {
  createThreadConnectorSignals,
  type ThreadConnectorSignals,
} from "./thread-connector-signals.ts";
import { createConnectorCardSignalsRegistry } from "./connector-action-block.ts";
import { createWalletCardSignalsRegistry } from "./wallet-action-block.ts";
import {
  createMailDraftCardSignalsRegistry,
  type MailDraftCardSignalsRegistry,
} from "./mail-draft.ts";
import {
  createMailDraftBatchCardSignalsRegistry,
  type MailDraftBatchCardSignalsRegistry,
} from "./mail-draft-batch.ts";
import { embedMarkdownArtifacts$ } from "./markdown-artifacts.ts";
import { createChatMediaGalleries } from "./chat-media-gallery.ts";
import type { MarkdownCardRef } from "./markdown-card-ref.ts";
import { embedMarkdownMailDrafts$ } from "./markdown-mail-drafts.ts";
import { runOptionsFromModelProviderSelection } from "./model-selection-request.ts";
import {
  cardSlotUrl,
  classifyChatAttachment,
  markdownMailDraftBatchLinks,
  type CardDescriptorBlock,
} from "./parse-body-blocks.ts";
import { createPermissionCardSignalsRegistry } from "./permission-card-signals.ts";
import { createPermissionBatchCardSignalsRegistry } from "./permission-batch-signals.ts";
import { createGmailAttachmentRegistry } from "./gmail-attachment.ts";
import { createSubscriptionResetCardSignalsRegistry } from "./subscription-reset-block.ts";
import { createPlanUpgradeCardSignalsRegistry } from "./plan-upgrade-block.ts";
import { serverUnreadAt$ } from "./sidebar-unread-threads.ts";
import {
  createThreadActivitySummarySignals,
  type ThinkingSummaries,
} from "./thread-activity-summary.ts";
import {
  createThreadFollowupSignals,
  noThreadFollowup,
  type ThreadFollowupSignals,
} from "./thread-followup.ts";
import { unreadThroughAt } from "./unread-through-at.ts";
import { canonicalUserMessageFileUrl } from "./user-message-files.ts";

const L = logger("ChatThread");

const noOpComposerDraftAction$ = command(
  (_context, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    return Promise.resolve();
  },
);

// ---------------------------------------------------------------------------
// Thinking-indicator constants and helpers
// ---------------------------------------------------------------------------

const DONE_PHRASE_COUNT = 8;

function formatDonePhrase(
  lastEvent: ChatEvent | undefined,
  monthDayTimeFormat: Intl.DateTimeFormat,
): string {
  const time = lastEvent
    ? monthDayTimeFormat.format(new Date(lastEvent.createdAt))
    : i18n.t(($) => {
        return $.chat.run.justNow;
      });
  const phraseIndex = lastEvent?.id
    ? lastEvent.id.charCodeAt(lastEvent.id.length - 1) % DONE_PHRASE_COUNT
    : 0;
  switch (phraseIndex) {
    case 0: {
      return i18n.t(
        ($) => {
          return $.chat.run.done.wrappedUp;
        },
        { time },
      );
    }
    case 1: {
      return i18n.t(
        ($) => {
          return $.chat.run.done.allDone;
        },
        { time },
      );
    }
    case 2: {
      return i18n.t(
        ($) => {
          return $.chat.run.done.delivered;
        },
        { time },
      );
    }
    case 3: {
      return i18n.t(
        ($) => {
          return $.chat.run.done.finished;
        },
        { time },
      );
    }
    case 4: {
      return i18n.t(
        ($) => {
          return $.chat.run.done.wrap;
        },
        { time },
      );
    }
    case 5: {
      return i18n.t(
        ($) => {
          return $.chat.run.done.missionComplete;
        },
        { time },
      );
    }
    case 6: {
      return i18n.t(
        ($) => {
          return $.chat.run.done.signedOff;
        },
        { time },
      );
    }
    default: {
      return i18n.t(
        ($) => {
          return $.chat.run.done.doneAndDusted;
        },
        { time },
      );
    }
  }
}

// ---------------------------------------------------------------------------
// Sub-factory: remote thread draft fetching
// ---------------------------------------------------------------------------

function createThreadMeta(threadId: string) {
  return threadMeta(threadId);
}

function createThreadMetadata(threadMeta$: Computed<ThreadMeta | null>) {
  const threadExists$ = computed((get) => {
    return get(threadMeta$) !== null;
  });
  const threadTitle$ = computed((get): string | null => {
    return get(threadMeta$)?.title ?? null;
  });
  const threadTitleParts$ = computed((get) => {
    return getChatThreadTitleParts(get(threadTitle$));
  });
  const threadTitleEmoji$ = computed((get) => {
    return get(threadTitleParts$).emoji;
  });
  const threadTitleText$ = computed((get) => {
    return get(threadTitleParts$).text;
  });
  return {
    threadExists$,
    threadTitle$,
    threadTitleEmoji$,
    threadTitleText$,
  };
}

// ---------------------------------------------------------------------------
// Sub-factory: composer model override
// ---------------------------------------------------------------------------

function createModelSelection(
  threadId: string,
  threadMeta$: Computed<ThreadMeta | null>,
) {
  const selectedModel$ = computed((get): string | null => {
    const threadMeta = get(threadMeta$);
    return threadMeta?.selectedModel ?? null;
  });

  const setModelSelection$ = command(
    async (
      { set },
      value: ModelProviderSelection | null,
      signal: AbortSignal,
    ) => {
      await set(
        patchChatThreadModelSelection$,
        { threadId, modelSelection: value },
        signal,
      );
      signal.throwIfAborted();
    },
  );

  const modelSettings$ = computed((get) => {
    return get(threadMeta$)?.modelSettings ?? {};
  });

  /**
   * The selection the composer shows and sends. A pin without an offered route
   * runs as Auto (null).
   */
  const effectiveSelectedModel$ = computed(
    async (get): Promise<string | null> => {
      const models = await get(userModels$);
      const storedModel = get(selectedModel$);
      if (storedModel === null || isAutoSelectedModel(storedModel)) {
        return null;
      }
      return findUserModel(models, storedModel) !== undefined
        ? storedModel
        : null;
    },
  );

  const codexServiceTier$ = computed(async (get) => {
    const [models, selectedModel] = await Promise.all([
      get(userModels$),
      get(effectiveSelectedModel$),
    ]);
    const tier = get(threadMeta$)?.serviceTier;
    if (
      !tier ||
      !isServiceTierAvailableForSelection({ models, selectedModel, tier })
    ) {
      return undefined;
    }
    return tier === "priority" ? ("fast" as const) : tier;
  });

  const {
    oauthAvailable$: selectedModelOauthAvailable$,
    configure$: configureSelectedModel$,
  } = createPersonalModelProviderAuthSignals(effectiveSelectedModel$);

  return {
    selectedModel$,
    effectiveSelectedModel$,
    codexServiceTier$,
    modelSettings$,
    selectedModelOauthAvailable$,
    configureSelectedModel$,
    setModelSelection$,
  };
}

interface ModelSelectionForSend {
  readonly selection: ModelProviderSelection;
}

function createModelSelectionForSend({
  selectedModel$,
  effectiveSelectedModel$,
  codexServiceTier$,
  setModelSelection$,
}: {
  selectedModel$: Computed<string | null>;
  effectiveSelectedModel$: Computed<Promise<string | null>>;
  codexServiceTier$: Computed<Promise<"fast" | "ultrafast" | undefined>>;
  setModelSelection$: Command<
    Promise<void>,
    [ModelProviderSelection | null, AbortSignal]
  >;
}) {
  return command(
    async (
      { get, set },
      signal: AbortSignal,
    ): Promise<ModelSelectionForSend> => {
      const [selectedModel, codexServiceTier] = await Promise.all([
        get(effectiveSelectedModel$),
        get(codexServiceTier$),
      ]);
      signal.throwIfAborted();
      // A pin without an offered route is shown as Auto. Switch the thread to
      // Auto the way the picker does, so the send runs what the composer shows
      // without changing the member's default model.
      if (
        selectedModel === null &&
        !sameSelectedModel(selectedModel, get(selectedModel$))
      ) {
        await set(setModelSelection$, { selectedModel: null }, signal);
        signal.throwIfAborted();
      }
      return {
        selection: { selectedModel, codexServiceTier },
      };
    },
  );
}

const copyEvent$ = command(
  async (_ctx, payload: ChatClipboardPayload, signal: AbortSignal) => {
    signal.throwIfAborted();
    const copied = await writeChatMessageToClipboard(payload);
    signal.throwIfAborted();
    return copied;
  },
);

// ---------------------------------------------------------------------------
// Sub-factory: paginated chat events
// ---------------------------------------------------------------------------

function firstRunIdForGroup(group: ChatEventGroup): string | undefined {
  return group.events.find((event) => {
    return event.runId !== undefined;
  })?.runId;
}

// While a run is active or a prompt is being sent, a conversation that ends
// with the user turn gets an empty assistant turn whose status row shows the
// thinking indicator. Queued automation groups trail the active groups.
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].question.grant.duration$
function withPendingAssistantGroup(
  groups: ChatEventGroup[],
  activeCount: number,
  runActive: boolean,
): ChatEventGroup[] {
  if (!runActive) {
    return groups;
  }
  // With only queued automation, the empty turn opens the conversation.
  const lastActive = groups[activeCount - 1];
  if (lastActive !== undefined && lastActive.role !== "user") {
    return groups;
  }
  return [
    ...groups.slice(0, activeCount),
    {
      beginEventId: replyTurnKey(lastActive),
      runModel: lastActive?.events.at(-1)?.runModel,
      role: "assistant",
      events: [],
    },
    ...groups.slice(activeCount),
  ];
}

interface ChatEventRenderResources {
  readonly trees: ReadonlyMap<string, Root>;
  readonly userMessageDocuments: ReadonlyMap<string, UserMessageRenderDocument>;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].question.grant.duration$
function renderChatGroups(
  groups: readonly ChatEventGroup[],
  resources: ChatEventRenderResources,
): ChatEventGroup[] {
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.question.grant.duration$
  return groups.map((group) => {
    return {
      ...group,
      // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.userMessageRenderDocument.voicePlayer.elapsed$
      events: group.events.map((event) => {
        const document = resources.userMessageDocuments.get(event.id);
        return {
          ...event,
          tree: resources.trees.get(event.id),
          userMessageRenderDocument:
            document?.document === chatEventUserMessage(event)
              ? document
              : undefined,
        };
      }),
    };
  });
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.allSemanticChatGroups$.result[].question.grant.duration$
function createRenderedChatGroups(
  semanticGroups$: ChatEventSignals["semanticGroups$"],
  runActive$: Computed<boolean>,
  eventRenderResources$: Computed<ChatEventRenderResources>,
) {
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].question.grant.duration$
  const allSemanticChatGroups$ = computed((get): ChatEventGroup[] => {
    // Storage has already reconciled optimistic and persisted rows by ID.
    // Keep the same turns as the status and follow-up projections.
    const { activeGroups, allGroups } = get(semanticGroups$);
    // Resolve each run before windowing can separate a reply from its prompt.
    const modelsByRun = new Map<string, string>();
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.events[].userMessageRenderDocument.voicePlayer.elapsed$
    const groups = allGroups.map(({ role, events }) => {
      return {
        beginEventId: events[0]!.event.id,
        role,
        events: enrichedChatEventsFromSemantic(events, modelsByRun),
      };
    });
    return withPendingAssistantGroup(
      groups,
      activeGroups.length,
      get(runActive$),
    );
  });

  // Full-transcript consumers keep access to resources already prepared by
  // the window without creating resources for the rest of the transcript.
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].question.grant.duration$
  const allChatGroups$ = computed((get): ChatEventGroup[] => {
    return renderChatGroups(
      get(allSemanticChatGroups$),
      get(eventRenderResources$),
    );
  });
  return {
    allSemanticChatGroups$,
    allChatGroups$,
  };
}

interface UserMessagePartRegistries {
  readonly artifactCardSignals: ArtifactCardSignalsRegistry;
}

function chatEventUserMessage(
  event: ChatEvent,
): UserMessageDocument | undefined {
  return "userMessage" in event ? event.userMessage : undefined;
}

const registerUserMessageRenderDocument$ = command(
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.voicePlayer.elapsed$
  (
    { set },
    document: UserMessageDocument,
    registries: UserMessagePartRegistries,
    event: ChatEvent,
    question: ElicitationActionDescriptor | undefined,
  ): UserMessageRenderDocument => {
    const readableDocument = userMessageDocumentSchema.parse(document);
    const visualizationPreferences = readableDocument.parts
      .map((part) => {
        return part.type === "additional_info"
          ? parseComposerVisualizationPreferences(part.text)
          : undefined;
      })
      .find((preferences) => {
        return preferences !== undefined;
      });
    const clips = readableDocument.parts.flatMap((part) => {
      return part.type === "voice" ? part.clips : [];
    });
    const parts = readableDocument.parts.flatMap<UserMessageRenderPart>(
      (part, index) => {
        if (part.type === "additional_info" || part.type === "voice") {
          return [];
        }
        if (part.type === "text") {
          const context = readableDocument.parts[index - 1];
          const answer =
            readOptionsAnswer(event, context, part.text) ??
            readQuestionAnswer(context, part.text, question);
          if (answer) {
            return [answer];
          }
        }
        let rendered: UserMessageRenderPart;
        if (isChatRunReference(part)) {
          rendered = { type: "source", kind: "chat", part };
        } else {
          switch (part.type) {
            case "automation": {
              rendered = { type: "automation", part };
              break;
            }
            case "model": {
              rendered = { type: "model", part };
              break;
            }
            case "source": {
              rendered =
                part.kind === "mcp"
                  ? { type: part.type, kind: "mcp", part }
                  : { type: part.type, kind: "external", part };
              break;
            }
            case "file": {
              if (isGmailRunFile(part)) {
                // Run-only inputs have no user-facing preview or download URL.
                rendered = {
                  type: "inline",
                  part: { type: "text", text: part.filenameSnapshot + "\n" },
                };
                break;
              }
              const attachment = {
                filename: part.filenameSnapshot,
                url: canonicalUserMessageFileUrl(part.fileId),
                contentType: part.contentType,
              };
              rendered = {
                type: part.type,
                part,
                signals: set(registries.artifactCardSignals.register$, {
                  ...attachment,
                  kind: classifyChatAttachment(attachment),
                }),
              };
              break;
            }
            case "feedback": {
              rendered = { type: part.type, part };
              break;
            }
            default: {
              rendered = { type: "inline", part };
            }
          }
        }
        const context = readSuggestionContext(
          readableDocument.parts[index - 1],
        );
        return [
          rendered.type === "feedback" && context
            ? { ...rendered, suggestionContext: context }
            : rendered,
        ];
      },
    );
    if (event.contextType === "email") {
      parts.push({
        type: "source",
        kind: "external",
        part: { type: "source", kind: "email" },
      });
    }
    return {
      ...(clips.length ? { voicePlayer: createVoicePlayer(clips) } : {}),
      // Registration uses the raw document identity across window updates.
      document,
      parts,
      ...(visualizationPreferences ? { visualizationPreferences } : {}),
    };
  },
);

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].userMessageRenderDocument.voicePlayer.elapsed$
function enrichedChatEventsFromSemantic(
  entries: readonly SemanticChatEventState[],
  modelsByRun: Map<string, string>,
): EnrichedChatEvent[] {
  return entries.map((entry) => {
    const { event, isQueued, inputCreatedAt, inputOriginId } = entry;
    const { runId } = event;
    let runModel = runId === undefined ? undefined : modelsByRun.get(runId);
    if (runModel === undefined && "userMessage" in event) {
      runModel = modelSelectionFromUserMessage(
        event.userMessage,
      )?.selectedModel;
      if (runId !== undefined && runModel !== undefined) {
        modelsByRun.set(runId, runModel);
      }
    }
    return {
      ...event,
      runModel,
      tree: undefined,
      isQueued,
      inputCreatedAt,
      inputOriginId,
      userMessageRenderDocument: undefined,
    };
  });
}

type SemanticChatGroups = GenericSemanticChatGroups<SemanticChatEventState>;

// After the thread goes idle, the last assistant turn of a run shows the
// finished row with its completion time and recommended followups.
function runFinishedFromGroups(groups: SemanticChatGroups): boolean {
  const { activeGroups } = groups;
  const lastGroup = activeGroups.at(-1);
  if (lastGroup?.role !== "assistant") {
    return false;
  }
  const lastAssistantEvent = lastGroup.events.at(-1)?.event;
  return (
    lastAssistantEvent !== undefined &&
    Boolean(lastAssistantEvent.runId) &&
    !isCancelledRunEvent(lastAssistantEvent)
  );
}

function defaultThinkingIndicators(): ThinkingIndicators {
  return { kind: "thinking", runId: null, messages: [] };
}

function createEventSemanticSignals(
  semanticGroups$: ChatEventSignals["semanticGroups$"],
  {
    serverRunState$,
    hasOptimisticUserMessage$,
    thinkingSummaries$,
    runActive$,
  }: ThinkingIndicatorSources & { runActive$: Computed<boolean> },
) {
  const thinkingIndicators$ = computed(
    async (get): Promise<ThinkingIndicators | null> => {
      const serverRunState = get(serverRunState$);
      if (serverRunState === "running") {
        const summaries = await get(thinkingSummaries$);
        return summaries
          ? {
              kind: "thinking",
              runId: summaries.runId,
              messages: summaries.messages,
            }
          : defaultThinkingIndicators();
      }
      if (serverRunState === "queued") {
        return { kind: "queued" };
      }
      // A prompt still being sent is about to start or steer a run.
      return get(hasOptimisticUserMessage$)
        ? defaultThinkingIndicators()
        : null;
    },
  );
  // The message list only places the status row; the row subscribes to the
  // indicator content itself.
  const thinkingIndicatorsShown$ = computed(async (get): Promise<boolean> => {
    return (await get(thinkingIndicators$)) !== null;
  });
  const runFinished$ = computed((get): Promise<boolean> => {
    return Promise.resolve(
      !get(runActive$) && runFinishedFromGroups(get(semanticGroups$)),
    );
  });
  const donePhrase$ = computed((get): Promise<string> => {
    get(locale$);
    const lastEvent = get(semanticGroups$)
      .allGroups.at(-1)
      ?.events.at(-1)?.event;
    return Promise.resolve(
      formatDonePhrase(lastEvent, get(monthDayTimeFormat$)),
    );
  });
  return {
    thinkingIndicators$,
    thinkingIndicatorsShown$,
    runFinished$,
    donePhrase$,
  };
}

function latestRunFinishCreatedAtFromRaw(
  raw: readonly ChatEvent[],
): string | undefined {
  for (let index = raw.length - 1; index >= 0; index--) {
    const event = raw[index]!;
    if (
      event.seqId !== undefined &&
      isChatRunTerminalEventType(event.eventType)
    ) {
      return event.createdAt;
    }
  }
  return undefined;
}

interface EventTreeRegistries {
  readonly gmailTriggers: ReturnType<typeof createGmailTriggerRegistry>;
  readonly gmailAttachments: ReturnType<typeof createGmailAttachmentRegistry>;
  readonly chatActionContext: ChatActionContext;
  readonly subscriptionResetCardSignals: ReturnType<
    typeof createSubscriptionResetCardSignalsRegistry
  >;
  readonly artifactCardSignals: ArtifactCardSignalsRegistry;
  readonly threadConnectors: ThreadConnectorSignals;
  readonly connectorCardSignals: ReturnType<
    typeof createConnectorCardSignalsRegistry
  >;
  readonly connectorAccountActionCardSignals: ReturnType<
    typeof createConnectorAccountActionCardSignalsRegistry
  >;
  readonly remoteDeviceApprovalSignals: ReturnType<
    typeof createRemoteDeviceApprovalRegistry
  >;
  readonly permissionCardSignals: ReturnType<
    typeof createPermissionCardSignalsRegistry
  >;
  readonly permissionBatchCardSignals: ReturnType<
    typeof createPermissionBatchCardSignalsRegistry
  >;
  readonly bankingCardSignals: ReturnType<
    typeof createBankingCardSignalsRegistry
  >;
  readonly walletCardSignals: ReturnType<
    typeof createWalletCardSignalsRegistry
  >;
  readonly browserUserActionCardSignals: ReturnType<
    typeof createBrowserUserActionCardSignalsRegistry
  >;
  readonly elicitationActionCardSignals: ReturnType<
    typeof createElicitationActionCardSignalsRegistry
  >;
  readonly optionsActionCardSignals: ReturnType<
    typeof createOptionsActionCardSignalsRegistry
  >;
  readonly browserAuthorizationCardSignals: ReturnType<
    typeof createBrowserAuthorizationCardSignalsRegistry
  >;
  readonly planUpgradeCardSignals: ReturnType<
    typeof createPlanUpgradeCardSignalsRegistry
  >;
  readonly mailDraftCardSignals: MailDraftCardSignalsRegistry;
  readonly mailDraftBatch: MailDraftBatchCardSignalsRegistry;
  readonly browserSessionSignals: ReturnType<
    typeof createBrowserSessionSignals
  >;
  readonly mermaidDiagrams: MermaidDiagramRegistry;
  readonly imageLoads: ImageLoadRegistry;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.result.signals.busy$
function createCardRefRegistrar(
  cards: EventTreeRegistries,
): Command<MarkdownCardRef, [CardDescriptorBlock]> {
  return command(
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.signals.busy$
    (
      { set },
      { type: kind, descriptor }: CardDescriptorBlock,
    ): MarkdownCardRef => {
      switch (kind) {
        case "gmail-trigger": {
          const { register$ } = cards.gmailTriggers;
          return { kind, signals: set(register$, descriptor) };
        }
        case "gmail-attachment": {
          const signals = set(cards.gmailAttachments.register$, descriptor);
          return { kind, signals };
        }
        case "subscription-reset": {
          const { register$ } = cards.subscriptionResetCardSignals;
          return { kind, signals: set(register$, descriptor) };
        }
        case "connector-action": {
          const { register$ } = cards.connectorCardSignals;
          return { kind, signals: set(register$, descriptor) };
        }
        case "connector-account-action": {
          const { register$ } = cards.connectorAccountActionCardSignals;
          return { kind, signals: set(register$, descriptor) };
        }
        case "remote-device-approval": {
          const { register$ } = cards.remoteDeviceApprovalSignals;
          const signals = set(register$, descriptor);
          return { kind, signals };
        }
        case "permission-batch-action": {
          return {
            kind,
            originalUrl: descriptor.originalUrl,
            signals: set(
              cards.permissionBatchCardSignals.register$,
              descriptor,
            ),
          };
        }
        case "permission-action": {
          return {
            kind,
            signals: set(cards.permissionCardSignals.register$, descriptor),
          };
        }
        case "unavailable-action": {
          return { kind };
        }
        case "browser-authorization": {
          return {
            kind,
            signals: set(
              cards.browserAuthorizationCardSignals.register$,
              descriptor,
            ),
          };
        }
        case "plan-upgrade": {
          return {
            kind,
            signals: set(cards.planUpgradeCardSignals.register$, descriptor),
          };
        }
        case "mail-draft": {
          return {
            kind,
            signals: set(cards.mailDraftCardSignals.register$, descriptor),
          };
        }
        case "browser-session": {
          return {
            kind,
            signals: cards.browserSessionSignals,
          };
        }
        case "banking-action": {
          return {
            kind,
            signals: set(cards.bankingCardSignals.register$, descriptor),
          };
        }
        case "wallet-action": {
          return {
            kind,
            signals: set(cards.walletCardSignals.register$, descriptor),
          };
        }
        case "browser-user-action": {
          return {
            kind,
            signals: set(
              cards.browserUserActionCardSignals.register$,
              descriptor,
            ),
          };
        }
        case "elicitation-action": {
          return {
            kind,
            signals: set(
              cards.elicitationActionCardSignals.register$,
              descriptor,
            ),
          };
        }
        case "options-action": {
          return {
            kind,
            signals: set(cards.optionsActionCardSignals.register$, descriptor),
          };
        }
      }
    },
  );
}

interface EventBodyIdentity {
  readonly content: string;
  readonly workflowRecap?: "chat";
  /** Finalizing the same text can complete a URL or enable code highlighting. */
  readonly streaming: boolean;
  readonly chatFormsEnabled: boolean;
  readonly mediaGalleryEnabled: boolean;
  readonly gmailActionsEnabled: boolean;
  readonly htmlPreview: "streaming" | "chat" | false;
}

interface EventTree extends EventBodyIdentity {
  readonly tree: Root | undefined;
  readonly previews?: readonly MarkdownHtmlPreviewSignals[];
  readonly previousTree?: Root;
  /** Diagram sources this event shows, prepared when it becomes visible. */
  readonly diagramCodes?: readonly string[];
}

interface RichEventTreePlan {
  readonly eventId: string;
  readonly body: EventBodyIdentity;
  readonly treeSource: string;
  readonly descriptors: readonly CardDescriptorBlock[];
}

function sameEventBody(entry: EventTree | undefined, body: EventBodyIdentity) {
  return (
    entry?.content === body.content &&
    entry.workflowRecap === body.workflowRecap &&
    entry.streaming === body.streaming &&
    entry.chatFormsEnabled === body.chatFormsEnabled &&
    entry.mediaGalleryEnabled === body.mediaGalleryEnabled &&
    entry.gmailActionsEnabled === body.gmailActionsEnabled &&
    entry.htmlPreview === body.htmlPreview
  );
}

function createEventTreeParser(registries: EventTreeRegistries) {
  const {
    chatActionContext,
    mermaidDiagrams,
    artifactCardSignals,
    mailDraftCardSignals,
    mailDraftBatch,
    imageLoads,
  } = registries;
  const registerCardRef$ = createCardRefRegistrar(registries);
  const embedGalleries$ = createChatMediaGalleries(chatActionContext.threadId);
  return command(
    (
      { get, set },
      plan: RichEventTreePlan,
      previous: readonly MarkdownHtmlPreviewSignals[] | undefined,
    ) => {
      const cards = new Map<string, MarkdownCardRef>();
      for (const descriptor of plan.descriptors) {
        cards.set(
          markdownCardKey(cardSlotUrl(descriptor)),
          set(registerCardRef$, descriptor),
        );
      }
      const tree = parseMarkdownTree(plan.treeSource, {
        streaming: plan.body.streaming,
        workflowRecap: plan.body.workflowRecap,
        math: true,
        mermaid: true,
        htmlPreview: plan.body.htmlPreview,
        cards,
        tableExportThreadId: chatActionContext.threadId,
      });
      if (plan.body.chatFormsEnabled) {
        // Split trusted slots once, before folded history can carry them forward.
        tree.children = tree.children.filter((node) => {
          const card = node.type === "element" ? node.data?.card : undefined;
          if (
            card?.kind !== "elicitation-action" ||
            !card.signals.questionDescriptor
          ) {
            return true;
          }
          tree.data ??= {};
          tree.data.question = card.signals;
          return false;
        });
      }
      const previews = plan.body.htmlPreview
        ? embedMarkdownHtmlPreviews(tree, location.href, (block, index) => {
            const prior = previous?.[index];
            if (!prior) {
              return;
            }
            const current = get(prior.block$);
            if (current.streaming) {
              set(prior.update$, block);
              return prior;
            }
            // A corrected, already committed fence needs a fresh document.
            return !block.streaming && block.html === current.html
              ? prior
              : undefined;
          })
        : undefined;
      const diagramCodes: string[] = [];
      embedMermaidSignals(tree, (code) => {
        diagramCodes.push(code);
        const diagram = mermaidDiagrams.register(code);
        return plan.body.streaming
          ? diagram
          : {
              ...diagram,
              openPreview$: diagramPreview(
                chatActionContext.threadId,
                plan.eventId,
                diagramCodes.length - 1,
              ),
            };
      });
      set(
        embedMarkdownArtifacts$,
        tree,
        artifactCardSignals,
        chatActionContext.threadId,
        plan.eventId,
      );
      set(embedMarkdownMailDrafts$, tree, mailDraftCardSignals, {
        registry: mailDraftBatch,
        sourceLinks: markdownMailDraftBatchLinks(
          plan.treeSource,
          plan.body.streaming && !/\s$/u.test(plan.body.content),
        ),
      });
      embedImageLoadSignals(tree, (url) => {
        return set(imageLoads.register$, url);
      });
      if (plan.body.mediaGalleryEnabled) {
        set(embedGalleries$, tree, plan.eventId);
      }
      return { tree, diagramCodes, previews };
    },
  );
}

function mayContainMedia(event: ChatEvent, content: string) {
  return (
    event.eventType === "output.message" && /[<\]]|https?:\/\//i.test(content)
  );
}

function needsTreeFeatures(event: ChatEvent): boolean {
  const content = event.content;
  if (
    !content ||
    !(
      hasChatFormContent(event, content) ||
      mayContainMedia(event, content) ||
      content.includes("#gmail-trigger?") ||
      content.includes("#gmail-attachment") ||
      (event.eventType === "output.message" && content.includes("html-preview"))
    )
  ) {
    return false;
  }
  return chatEventTreeContent(event) !== null;
}

function pendingEventTree(
  body: EventBodyIdentity,
  plainTree: Root | null,
  prior: EventTree | undefined,
): EventTree {
  // Keep a live frame mounted across the asynchronous parse of the next delta.
  if (body.htmlPreview && prior?.htmlPreview === "streaming") {
    return {
      ...body,
      tree: plainTree ?? undefined,
      previousTree: prior.tree ?? prior.previousTree,
      previews: prior.previews,
    };
  }
  return { ...body, tree: plainTree ?? undefined };
}

function hasChatFormContent(event: ChatEvent, content: string) {
  return (
    event.eventType === "output.message" &&
    (content.includes("/elicitation/") || content.includes("okou-options"))
  );
}

function allowsGmailAction(
  threadId: string,
  event: ChatEvent,
  features: Readonly<Record<FeatureSwitchKey, boolean>> | undefined,
  content: string,
) {
  return (
    features?.[FeatureSwitchKey.GoogleOAuthRemediation] === true &&
    event.eventType === "output.message" &&
    !(
      content.includes("#gmail-attachment?") &&
      content.includes("#gmail-trigger?")
    ) &&
    (gmailAttachmentRequest(content, threadId) !== null ||
      gmailTriggerLink(content, threadId) !== null)
  );
}

function planEventTreeUpdates(
  events: readonly ChatEvent[],
  current: ReadonlyMap<string, EventTree>,
  chatActionContext: ChatActionContext,
  features: Readonly<Record<FeatureSwitchKey, boolean>> | undefined,
) {
  let next: Map<string, EventTree> | undefined;
  const richPlans: RichEventTreePlan[] = [];
  for (const event of events) {
    const content = chatEventTreeContent(event);
    if (content === null) {
      continue;
    }
    const eventId = event.id;
    const streaming = isTransientOutputMessage(event);
    const body: EventBodyIdentity = {
      content,
      workflowRecap:
        event.eventType === "output.message" && startsWithWorkflowRecap(content)
          ? "chat"
          : undefined,
      streaming,
      chatFormsEnabled:
        features?.[FeatureSwitchKey.ChatForms] === true &&
        hasChatFormContent(event, content),
      mediaGalleryEnabled:
        features?.[FeatureSwitchKey.ChatMediaGallery] === true &&
        mayContainMedia(event, content),
      gmailActionsEnabled:
        !streaming &&
        allowsGmailAction(chatActionContext.threadId, event, features, content),
      htmlPreview:
        features?.[FeatureSwitchKey.MarkdownHtmlPreview] === true &&
        event.eventType === "output.message" &&
        content.includes("html-preview") &&
        (streaming ? "streaming" : "chat"),
    };
    if (sameEventBody(current.get(eventId), body)) {
      continue;
    }
    const plan = planChatEventBody(
      body,
      eventId,
      body.gmailActionsEnabled
        ? chatActionContext
        : { threadId: chatActionContext.threadId },
    );
    const plainTree = createPlainMarkdownTree(plan.treeSource, {
      mathEnabled: true,
    });
    next ??= new Map(current);
    next.set(eventId, pendingEventTree(body, plainTree, current.get(eventId)));
    if (plainTree === null) {
      richPlans.push({
        eventId,
        body,
        ...plan,
      });
    }
  }
  return { next, richPlans };
}

// Chat prewarms the same layout computeds that visible diagrams read, so
// pagination and scroll restoration can wait for layout. It allocates no URLs.
const prewarmMermaidDiagrams$ = command(
  async (
    { get },
    registry: MermaidDiagramRegistry,
    codes: readonly string[],
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    for (const code of new Set(codes)) {
      // The view owns each diagram's error fallback. A failed layout must
      // not stop prewarming other diagrams or fail chat synchronization.
      // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
      await settle(get(registry.register(code).diagram$));
      signal.throwIfAborted();
    }
  },
);

function createEventTreeSignals(registries: EventTreeRegistries) {
  const { chatActionContext } = registries;

  const internalEventTrees$ = state<ReadonlyMap<string, EventTree>>(new Map());
  const eventTrees$ = computed((get): ReadonlyMap<string, Root> => {
    const trees = new Map<string, Root>();
    for (const [eventId, entry] of get(internalEventTrees$)) {
      const tree = entry.tree ?? entry.previousTree;
      if (tree !== undefined) {
        trees.set(eventId, tree);
      }
    }
    return trees;
  });
  const parseEventTree$ = createEventTreeParser(registries);
  const parseRichEventTrees$ = command(
    async (
      { get, set },
      richPlans: readonly RichEventTreePlan[],
      signal: AbortSignal,
    ): Promise<void> => {
      await Promise.resolve();
      signal.throwIfAborted();
      const pending = get(internalEventTrees$);
      let parsed: Map<string, EventTree> | undefined;
      for (const plan of richPlans) {
        const pendingEntry = pending.get(plan.eventId);
        if (
          !pendingEntry ||
          !sameEventBody(pendingEntry, plan.body) ||
          pendingEntry.tree !== undefined
        ) {
          continue;
        }
        const parsedBody = set(parseEventTree$, plan, pendingEntry.previews);
        parsed ??= new Map(pending);
        parsed.set(plan.eventId, {
          ...plan.body,
          ...parsedBody,
        });
      }
      signal.throwIfAborted();
      if (parsed) {
        set(internalEventTrees$, parsed);
      }
    },
  );

  /**
   * Parses the markdown tree of every listed event that has none yet, or whose
   * body changed since it was parsed. Cards register here, ahead of the parse
   * that resolves their slots. Runs after every write that can change the
   * visible window, including scroll captures, so the unchanged path costs a
   * content lookup per event, not a plan.
   */
  const ensureEventTrees$ = command(
    async (
      { get, set },
      events: readonly ChatEvent[],
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      const features = events.some(needsTreeFeatures)
        ? await get(featureSwitches$)
        : undefined;
      signal.throwIfAborted();
      const current = get(internalEventTrees$);
      const { next, richPlans } = planEventTreeUpdates(
        events,
        current,
        chatActionContext,
        features,
      );
      if (next) {
        set(internalEventTrees$, next);
      }
      if (richPlans.length > 0) {
        await set(parseRichEventTrees$, richPlans, signal);
      }
      // Only prepared cards have registered signals. Start their subscriptions
      // under the panel owner, including re-entry with already cached trees.
      set(registries.threadConnectors.subscribe$, signal);
      set(registries.connectorAccountActionCardSignals.subscribe$, signal);
      set(registries.remoteDeviceApprovalSignals.subscribe$, signal);
      set(registries.bankingCardSignals.subscribe$, signal);
      set(registries.elicitationActionCardSignals.subscribe$, signal);
      set(registries.browserUserActionCardSignals.subscribe$, signal);
      set(registries.browserAuthorizationCardSignals.subscribe$, signal);
      set(registries.walletCardSignals.subscribe$, signal);
      set(registries.mailDraftBatch.subscribe$, signal);
    },
  );

  const diagramCodesForEvents$ = command(
    ({ get }, events: readonly ChatEvent[]): readonly string[] => {
      const trees = get(internalEventTrees$);
      return events.flatMap((event) => {
        return trees.get(event.id)?.diagramCodes ?? [];
      });
    },
  );

  return {
    eventTrees$,
    ensureEventTrees$,
    diagramCodesForEvents$,
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.internalUserMessageDocuments$
function createUserMessageRenderDocumentSignals(
  artifactCardSignals: ArtifactCardSignalsRegistry,
  eventTrees$: Computed<ReadonlyMap<string, Root>>,
) {
  const internalUserMessageDocuments$ = state<
    ReadonlyMap<string, UserMessageRenderDocument>
  >(new Map());
  // The window owns first registration. Keep prepared documents and their
  // shared card identities when an event leaves the window.
  const ensureUserMessageDocuments$ = command(
    ({ get, set }, events: readonly ChatEvent[]): void => {
      const current = get(internalUserMessageDocuments$);
      let next: Map<string, UserMessageRenderDocument> | undefined;
      const trees = get(eventTrees$);
      let pendingQuestion: ElicitationActionDescriptor | undefined;
      for (const event of events) {
        if (event.eventType === "output.message") {
          pendingQuestion =
            trees.get(event.id)?.data?.question?.questionDescriptor ??
            pendingQuestion;
          continue;
        }
        const document = chatEventUserMessage(event);
        const question = pendingQuestion;
        if (document) {
          pendingQuestion = undefined;
        }
        if (!document || current.get(event.id)?.document === document) {
          continue;
        }
        next ??= new Map(current);
        next.set(
          event.id,
          set(
            registerUserMessageRenderDocument$,
            document,
            { artifactCardSignals },
            event,
            question &&
              (question.requestId === event.id ||
                question.requestId === event.revokesEventId)
              ? question
              : undefined,
          ),
        );
      }
      if (next) {
        set(internalUserMessageDocuments$, next);
      }
    },
  );
  return { internalUserMessageDocuments$, ensureUserMessageDocuments$ };
}

function createCardInputReceipts(
  chatEvents$: Computed<readonly ChatEvent[]>,
): CardInputReceipts {
  return computed((get) => {
    const receipts = new Map<string, CardReceipt>();
    for (const event of get(chatEvents$)) {
      if (event.seqId === undefined) {
        continue;
      }
      if (event.eventType === "input.prompt") {
        receipts.set(event.id.toLowerCase(), "sent");
        if (event.revokesEventId !== undefined) {
          receipts.set(event.revokesEventId.toLowerCase(), "sent");
        }
      } else if (
        (event.eventType === "input.rejected" ||
          event.eventType === "control.revoke") &&
        event.revokesEventId !== undefined
      ) {
        receipts.set(
          event.revokesEventId.toLowerCase(),
          event.eventType === "input.rejected" ? "rejected" : "revoked",
        );
      }
    }
    return receipts;
  });
}

function createOptionsSelectionReceipts(
  chatEvents$: Computed<readonly ChatEvent[]>,
): OptionsSelectionReceipts {
  return computed((get) => {
    const selections = new Map<string, ChatOptionsSelection>();
    for (const event of get(chatEvents$)) {
      if (event.seqId === undefined || event.eventType !== "input.prompt") {
        continue;
      }
      const [part] = event.userMessage.parts;
      if (part?.type !== "additional_info" && part?.type !== "text") {
        continue;
      }
      const selection = readOptionsSelection(event, part.text);
      if (selection) {
        selections.set(selection.requestId, selection);
      }
    }
    return selections;
  });
}

const summaryOnly$ = computed(() => {
  return false;
});
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.eventRenderResources$.result.userMessageDocuments<ReadonlyMap>.voicePlayer.elapsed$
function createPagedEventResources({
  chatActionContext,
  chatEvents,
  prefillComposer$,
}: {
  readonly chatActionContext: ChatActionContext;
  readonly chatEvents: ChatEventSignals;
  readonly prefillComposer$: Command<void, [string]>;
}) {
  const { threadId } = chatActionContext;
  const artifactDetails = createMessageArtifactDetails(threadId);
  const mailDraftCardSignals = createMailDraftCardSignalsRegistry(threadId);
  const mailDraftBatch = createMailDraftBatchCardSignalsRegistry(
    threadId,
    mailDraftCardSignals,
  );
  const browserSessionSignals = createBrowserSessionSignals(
    threadId,
    summaryOnly$,
  );
  const artifactCardSignals =
    createArtifactCardSignalsRegistry(artifactDetails);
  const subscriptionResetCardSignals =
    createSubscriptionResetCardSignalsRegistry();
  const receipts$ = createCardInputReceipts(chatEvents.chatEvents$);
  const threadConnectors = createThreadConnectorSignals();
  const connectorCardSignals = createConnectorCardSignalsRegistry(
    threadConnectors,
    receipts$,
  );
  const connectorAccountActionCardSignals =
    createConnectorAccountActionCardSignalsRegistry(
      threadConnectors,
      receipts$,
    );
  const permissionCardSignals = createPermissionCardSignalsRegistry(receipts$);
  const permissionBatchCardSignals =
    createPermissionBatchCardSignalsRegistry(receipts$);
  const bankingCardSignals = createBankingCardSignalsRegistry(receipts$);
  const walletCardSignals = createWalletCardSignalsRegistry(chatActionContext);
  const browserUserActionCardSignals =
    createBrowserUserActionCardSignalsRegistry();
  const elicitationActionCardSignals =
    createElicitationActionCardSignalsRegistry(
      receipts$,
      chatEvents.chatEvents$,
    );
  const optionsSelections$ = createOptionsSelectionReceipts(
    chatEvents.chatEvents$,
  );
  const optionsActionCardSignals = createOptionsActionCardSignalsRegistry({
    receipts$,
    selections$: optionsSelections$,
    prefillComposer$,
  });
  const browserAuthorizationCardSignals =
    createBrowserAuthorizationCardSignalsRegistry(chatActionContext);
  const planUpgradeCardSignals = createPlanUpgradeCardSignalsRegistry();
  const mermaidDiagrams = createMermaidDiagramRegistry(openDiagramLightbox$);
  const imageLoads = createImageLoadRegistry();

  const { eventTrees$, ensureEventTrees$, diagramCodesForEvents$ } =
    createEventTreeSignals({
      chatActionContext,
      gmailTriggers: createGmailTriggerRegistry(receipts$),
      gmailAttachments: createGmailAttachmentRegistry(
        receipts$,
        threadConnectors,
      ),
      subscriptionResetCardSignals,
      artifactCardSignals,
      threadConnectors,
      connectorCardSignals,
      connectorAccountActionCardSignals,
      remoteDeviceApprovalSignals:
        createRemoteDeviceApprovalRegistry(receipts$),
      permissionCardSignals,
      permissionBatchCardSignals,
      bankingCardSignals,
      walletCardSignals,
      browserUserActionCardSignals,
      elicitationActionCardSignals,
      optionsActionCardSignals,
      browserAuthorizationCardSignals,
      planUpgradeCardSignals,
      mailDraftCardSignals,
      mailDraftBatch,
      browserSessionSignals,
      mermaidDiagrams,
      imageLoads,
    });

  const { internalUserMessageDocuments$, ensureUserMessageDocuments$ } =
    createUserMessageRenderDocumentSignals(artifactCardSignals, eventTrees$);
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.userMessageDocuments<ReadonlyMap>.voicePlayer.elapsed$
  const eventRenderResources$ = computed((get): ChatEventRenderResources => {
    return {
      trees: get(eventTrees$),
      userMessageDocuments: get(internalUserMessageDocuments$),
    };
  });
  return {
    artifactDetails,
    artifactCardSignals,
    eventRenderResources$,
    ensureUserMessageDocuments$,
    ensureEventTrees$,
    diagramCodesForEvents$,
    mermaidDiagrams,
    publicSignals: {
      cardInputReceipts$: receipts$,
      cardArtifactDetails: artifactDetails,
      subscribeBrowserSessions$: browserSessionSignals.subscribe$,
    },
  };
}

interface ThinkingIndicatorSources {
  readonly serverRunState$: Computed<RunIndicatorState>;
  readonly hasOptimisticUserMessage$: Computed<boolean>;
  readonly thinkingSummaries$: Computed<Promise<ThinkingSummaries | null>>;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.allSemanticChatGroups$.result[].question.grant.duration$
function createPagedEventProjections({
  chatEvents,
  thinkingSources,
  eventRenderResources$,
}: {
  chatEvents: ChatEventSignals;
  thinkingSources: ThinkingIndicatorSources;
  eventRenderResources$: Computed<ChatEventRenderResources>;
}) {
  const { chatEvents$, semanticGroups$, hasEvents$ } = chatEvents;
  const { serverRunState$, hasOptimisticUserMessage$ } = thinkingSources;
  // Transcript activity includes server-queued and unacknowledged input;
  // unlike sending$, it is not just a live Run that has not been cancelled.
  const runActive$ = computed((get): boolean => {
    return get(serverRunState$) !== null || get(hasOptimisticUserMessage$);
  });
  return {
    chatEvents$,
    hasEvents$,
    latestRunId$: chatEvents.latestRunId$,
    liveRunId$: chatEvents.liveRunId$,
    latestRunFinishCreatedAt$: computed((get) => {
      return Promise.resolve(latestRunFinishCreatedAtFromRaw(get(chatEvents$)));
    }),
    ...createEventSemanticSignals(semanticGroups$, {
      ...thinkingSources,
      runActive$,
    }),
    ...createRenderedChatGroups(
      semanticGroups$,
      runActive$,
      eventRenderResources$,
    ),
  };
}

interface MarkThreadReadDeps {
  threadId: string;
  latestRunFinishCreatedAt$: Computed<Promise<string | undefined>>;
  locallyMarkedReadAt$: State<string | undefined>;
}

/**
 * The newest instant this open thread has to be read through.
 *
 * A Run leaves a terminal event in the local projection. The server may have
 * observed a newer terminal event than the local projection, so read through
 * the later of the two timestamps.
 */
function createUnreadThroughAt$(
  threadId: string,
  latestRunFinishCreatedAt$: Computed<Promise<string | undefined>>,
) {
  const unreadAt$ = serverUnreadAt$(threadId);
  return computed(async (get): Promise<string | undefined> => {
    const [runFinishAt, serverUnreadAt] = await Promise.all([
      get(latestRunFinishCreatedAt$),
      get(unreadAt$),
    ]);
    return unreadThroughAt(runFinishAt, serverUnreadAt);
  });
}

function createMarkThreadReadIfNeeded({
  threadId,
  latestRunFinishCreatedAt$,
  locallyMarkedReadAt$,
}: MarkThreadReadDeps) {
  const optimisticCreateUnsettled$ =
    optimisticChatThreadCreateUnsettled(threadId);
  const unreadThroughAt$ = createUnreadThroughAt$(
    threadId,
    latestRunFinishCreatedAt$,
  );
  return command(async ({ get, set }, sig: AbortSignal) => {
    const latestRunFinishCreatedAt = await get(unreadThroughAt$);
    sig.throwIfAborted();
    if (
      !latestRunFinishCreatedAt ||
      (get(panelCollapsed$) &&
        get(currentRightThread$)?.threadId === threadId &&
        get(currentLeftThread$)?.threadId !== threadId)
    ) {
      return;
    }
    if (get(optimisticCreateUnsettled$)) {
      L.debug("markRead$ optimistic thread create unsettled, skip", {
        threadId,
        latestRunFinishCreatedAt,
      });
      return;
    }

    const lastReadAt = get(locallyMarkedReadAt$);
    if (
      lastReadAt !== undefined &&
      compareCreatedAt(lastReadAt, latestRunFinishCreatedAt) >= 0
    ) {
      return;
    }

    const newLastReadAt = await set(markChatThreadRead$, { threadId }, sig);
    sig.throwIfAborted();
    // A response that resolves after a newer delivery already arrived must not
    // record a read mark past it, or the newer unread would be swallowed
    // without ever being read.
    const heldLastReadAt = get(locallyMarkedReadAt$);
    if (
      newLastReadAt !== null &&
      (heldLastReadAt === undefined ||
        compareCreatedAt(newLastReadAt, heldLastReadAt) > 0)
    ) {
      set(locallyMarkedReadAt$, newLastReadAt);
    }
    // No sidebar reload needed: markRead$ records an optimistic read mark
    // that hides the indicators' `unreadAt` until a newer one arrives, so the
    // unread dot clears without refetching the thread list.
  });
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.resourceCatalog.copyId$
function createEventChangeEffects({
  threadId,
  chatEvents,
  projections,
  scroll,
  syncVisibleEventTrees$,
}: {
  readonly threadId: string;
  readonly chatEvents: ChatEventSignals;
  readonly projections: Pick<
    ReturnType<typeof createPagedEventProjections>,
    "latestRunFinishCreatedAt$"
  >;
  readonly scroll: ChatThreadScrollSignals;
  readonly syncVisibleEventTrees$: Command<
    Promise<void>,
    [boolean, AbortSignal]
  >;
}) {
  const resourceCatalog = createThreadResourceCatalog(threadId);
  const locallyMarkedReadAt$ = state<string | undefined>(undefined);
  const markThreadReadIfNeeded$ = createMarkThreadReadIfNeeded({
    threadId,
    latestRunFinishCreatedAt$: projections.latestRunFinishCreatedAt$,
    locallyMarkedReadAt$,
  });
  const updateEventPresentation$ = command(
    async (
      { set },
      followLatest: boolean,
      signal: AbortSignal,
    ): Promise<void> => {
      await set(syncVisibleEventTrees$, true, signal);
      signal.throwIfAborted();
      // Presentation can span reader input. Use its latest captured intent,
      // not the stale atom or hidden DOM from the start of this batch.
      const scrollPosition = followLatest
        ? null
        : set(scroll.readCapturedThreadScrollPosition$);
      // A background tab may suspend RAF. Receiving the next batch must not
      // wait for the viewport; a newer scroll request supersedes this one.
      detach(
        set(scroll.autoScroll$, scrollPosition, signal),
        Reason.Deferred,
        "align the updated transcript after paint",
      );
    },
  );
  const afterEventsChange$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      const hasOptimisticUserMessage = get(
        chatEvents.hasOptimisticUserMessage$,
      );
      // Only a local optimistic send explicitly requests the tail. Ordinary
      // batches use current captured intent after presentation, without reading
      // the empty or hidden DOM or assuming an older saved atom is still current.
      await Promise.all([
        set(updateEventPresentation$, hasOptimisticUserMessage, signal),
        set(markThreadReadIfNeeded$, signal),
      ]);
      signal.throwIfAborted();
    },
  );
  const eventChangeHandler: ChatEventChangeHandler = Object.freeze({
    command$: afterEventsChange$,
  });
  return { resourceCatalog, eventChangeHandler, markThreadReadIfNeeded$ };
}

function createChatEventPresentationLifecycle({
  chatEvents,
  eventChangeHandler,
  syncVisibleEventTrees$,
  initialEventsReady$,
}: {
  readonly chatEvents: ChatEventSignals;
  readonly eventChangeHandler: ChatEventChangeHandler;
  readonly syncVisibleEventTrees$: Command<
    Promise<void>,
    [boolean, AbortSignal]
  >;
  readonly initialEventsReady$: State<boolean>;
}) {
  const setup$ = command(
    async ({ set }, signal: AbortSignal): Promise<void> => {
      set(
        registerChatEventChangeHandler$,
        chatEvents.chatEvents$,
        eventChangeHandler,
        signal,
      );
      await set(syncVisibleEventTrees$, false, signal);
      // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
      const result = await settle(set(chatEvents.setup$, signal), signal);
      if (!result.ok) {
        set(initialEventsReady$, true);
        throw result.error;
      }
    },
  );
  const catchUp$ = command(
    async ({ set }, signal: AbortSignal): Promise<void> => {
      // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
      const result = await settle(set(chatEvents.catchUp$, signal), signal);
      set(initialEventsReady$, true);
      if (!result.ok) {
        throw result.error;
      }
    },
  );
  return { setup$, catchUp$ };
}

const EARLIER_GROUPS_LOAD_TOP_THRESHOLD_PX = 100;
// Safari reverts a scrollTop write made while its scrolling thread still
// animates a gesture, momentum, or smooth scroll. Every animated frame delivers
// a scroll event, so a quiet interval means the compensation write will stick.
const EARLIER_GROUPS_LOAD_SCROLL_SETTLE_MS = 150;

/**
 * Loads earlier groups once scrolling settles near the top. Every scroll
 * restarts the wait, so the prepend and its scroll compensation never land
 * while the browser is still moving the viewport.
 */
function createLoadEarlierGroupsAfterScroll(
  scroll: ChatThreadScrollSignals,
  loadMoreGroups$: Command<Promise<boolean>, [AbortSignal]>,
) {
  const loadEarlierGroupsNearTop$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<boolean> => {
      const container = get(scroll.scrollContainer$);
      if (
        !container ||
        container.scrollTop > EARLIER_GROUPS_LOAD_TOP_THRESHOLD_PX
      ) {
        return false;
      }
      const scrollPosition = set(scroll.readRenderedThreadScrollPosition$);
      const didPrepend = await set(loadMoreGroups$, signal);
      signal.throwIfAborted();
      if (didPrepend) {
        await set(scroll.autoScroll$, scrollPosition, signal);
        signal.throwIfAborted();
      }
      return didPrepend;
    },
  );
  return debounceCommand(
    loadEarlierGroupsNearTop$,
    EARLIER_GROUPS_LOAD_SCROLL_SETTLE_MS,
  );
}

interface ChatThreadMessagePipelineOptions {
  chatActionContext: ChatActionContext;
  chatEvents: ChatEventSignals;
  activity: ThreadActivitySummarySignals;
  prefillComposer$: Command<void, [string]>;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.resourceCatalog.copyId$
function createChatThreadMessagePipeline({
  chatActionContext,
  chatEvents,
  activity,
  prefillComposer$,
}: ChatThreadMessagePipelineOptions) {
  const { threadId } = chatActionContext;
  // Position is created before scroll writers are wired to the render window.
  const position = createThreadScrollPositionSignals(threadId);
  const resources = createPagedEventResources({
    chatActionContext,
    chatEvents,
    prefillComposer$,
  });
  const usage = createChatRunUsageSignals(
    threadId,
    chatEvents.terminatedRunIds$,
  );
  const projections = createPagedEventProjections({
    chatEvents,
    thinkingSources: {
      serverRunState$: chatEvents.serverRunState$,
      hasOptimisticUserMessage$: chatEvents.hasOptimisticUserMessage$,
      thinkingSummaries$: activity.thinkingSummaries$,
    },
    eventRenderResources$: resources.eventRenderResources$,
  });
  const initialEventsReady$ = state(false);
  const initialEventsReadyView$ = computed((get): boolean => {
    return get(initialEventsReady$);
  });
  const agentActivity = createAgentActivity(
    chatEvents,
    projections.thinkingIndicators$,
  );
  const renderWindow = createChatRenderWindow({
    threadId,
    syncRun$: agentActivity.sync$,
    allSemanticChatGroups$: projections.allSemanticChatGroups$,
    threadScrollPosition$: position.threadScrollPosition$,
    eventRenderResources$: resources.eventRenderResources$,
    ensureUserMessageDocuments$: resources.ensureUserMessageDocuments$,
    ensureEventTrees$: resources.ensureEventTrees$,
    diagramCodesForEvents$: resources.diagramCodesForEvents$,
    mermaidDiagrams: resources.mermaidDiagrams,
    syncVisibleRunUsage$: usage.syncVisibleRuns$,
    initialEventsReady$,
  });
  const afterPositionChanged$ = createEnsureVisibleEventTreesAfterScroll(
    renderWindow.ensureVisibleEventTrees$,
    renderWindow.transcriptPages.rangePrepared$,
  );
  const scroll = createChatThreadScrollSignals(
    threadId,
    position,
    {
      afterThreadScrollPositionChanged$: afterPositionChanged$,
      positionInSpacer$: renderWindow.transcriptPages.positionInSpacer$,
      awaitingAnchor$: renderWindow.transcriptPages.awaitingAnchor$,
      tailMounted$: renderWindow.transcriptPages.tailMounted$,
      preloadPreviousRenderWindowForEvent$:
        renderWindow.preloadPreviousRenderWindowForEvent$,
      loadEarlierGroups$: renderWindow.loadMoreRenderedChatGroups$,
    },
    chatEvents,
    initialEventsReadyView$,
  );
  const effects = createEventChangeEffects({
    threadId,
    chatEvents,
    projections,
    scroll,
    syncVisibleEventTrees$: renderWindow.ensureVisibleEventTrees$,
  });
  const lifecycle = createChatEventPresentationLifecycle({
    chatEvents,
    eventChangeHandler: effects.eventChangeHandler,
    syncVisibleEventTrees$: renderWindow.ensureVisibleEventTrees$,
    initialEventsReady$,
  });
  // Recovery belongs to the latest run even while its rows are outside the window.
  const assistantErrorRecovery = createAssistantErrorRecoverySignals({
    threadId,
    chatEvents,
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>[].question.grant.duration$
    visibleRenderedChatGroups$: computed((get) => {
      return Promise.resolve(get(projections.allSemanticChatGroups$));
    }),
  });
  return {
    scroll,
    refreshArtifactPreviews$: resources.artifactCardSignals.refresh$,
    resourceCatalog: effects.resourceCatalog,
    markThreadReadIfNeeded$: effects.markThreadReadIfNeeded$,
    imageNavigation: createThreadImageNavigationSignals(
      threadId,
      projections.allChatGroups$,
      renderWindow.groupForEvent$,
    ),
    ...lifecycle,
    agentActivity,
    initialEventsReady$: initialEventsReadyView$,
    ...assistantErrorRecovery,
    ...projections,
    ...resources.publicSignals,
    visibleRunUsageSignals$: usage.visibleRunUsageSignals$,
    reloadUsage$: usage.reloadUsage$,
    ...renderWindow,
    loadEarlierGroupsAfterScroll$: createLoadEarlierGroupsAfterScroll(
      scroll,
      renderWindow.loadMoreRenderedChatGroups$,
    ),
  };
}

// ---------------------------------------------------------------------------
// Draft cache
// ---------------------------------------------------------------------------

type ThreadDraftPersistence = ReturnType<typeof createThreadDraftPersistence>;

export interface ThreadDraftOwner {
  readonly draft: DraftSignals;
  readonly persistence$: Computed<ThreadDraftPersistence>;
}

function createThreadDraftPersistence(
  threadId: string,
  draft: DraftSignals,
  threadDraft$: Computed<Promise<ChatThreadDraft | null>>,
) {
  const sync = createDraftSync(draft, threadId);
  return {
    ...sync,
    loadDraft$: sync.withRealtime(
      createThreadDraftLoad(threadDraft$, draft, sync.queueDraftSync$),
    ),
  };
}

function createThreadDraftOwner(threadId: string): ThreadDraftOwner {
  const draft = createDraftSignals();
  const persistence$ = computed(() => {
    return createThreadDraftPersistence(
      threadId,
      draft,
      createRemoteChatThreadDraft(threadId),
    );
  });
  return { draft, persistence$ };
}

// Keep the working set of recent drafts. Live panes, unfinished transfers
// and edits still waiting for persistence are never evicted.
const MAX_RECENT_DRAFTS = 24;
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return
const draftCache$ = computed((get) => {
  get(authenticatedSessionKey$);
  return state(new Map<string, ThreadDraftOwner>());
});

export const ensureThreadDraft$ = command(({ get, set }, threadId: string) => {
  const cache$ = get(draftCache$);
  const cache = get(cache$);
  const existing = cache.get(threadId);
  const entry = existing ?? createThreadDraftOwner(threadId);
  const next = new Map(cache);
  next.delete(threadId);
  next.set(threadId, entry);
  if (next.size > MAX_RECENT_DRAFTS) {
    const left = get(currentLeftThread$)?.threadId;
    const right = get(currentRightThread$)?.threadId;
    for (const [id, owner] of next) {
      if (next.size <= MAX_RECENT_DRAFTS || id === threadId) {
        break;
      }
      if (
        id === left ||
        id === right ||
        get(owner.draft.composerDraftHandoff$) ||
        get(get(owner.persistence$).hasUnsavedChanges$)
      ) {
        continue;
      }
      next.delete(id);
    }
  }
  set(cache$, next);
  return entry;
});

export const ensureDraft$ = command(
  ({ get, set }, threadId: string): DraftSignals => {
    const owner = set(ensureThreadDraft$, threadId);
    set(get(owner.persistence$).prepareLocalDraft$);
    return owner.draft;
  },
);

// ---------------------------------------------------------------------------
// Factory: createRunTracking
// ---------------------------------------------------------------------------

type ThreadActivitySummarySignals = ReturnType<
  typeof createThreadActivitySummarySignals
>;

interface RunTrackingDeps {
  threadId: string;
  messages: Pick<
    MessageListSignals,
    | "setup$"
    | "catchUp$"
    | "agentActivity"
    | "syncVisibleRows$"
    | "subscribeBrowserSessions$"
    | "cardArtifactDetails"
    | "resourceCatalog"
    | "refreshArtifactPreviews$"
    | "reloadUsage$"
  >;
  subscribeSessionOutput$: Command<void, [AbortSignal]>;
  subscribeThinkingSummaries$: ThreadActivitySummarySignals["subscribe$"];
}

const INITIAL_RENDER_GROUP_COUNT = 5;
const RENDER_GROUP_LOAD_INCREMENT = 10;

// A turn without events (the pending assistant turn) takes no window slot of
// its own; it stays with the turn before it.
function takesRenderWindowSlot(
  groups: readonly ChatEventGroup[],
  groupIndex: number,
): boolean {
  return groupIndex === 0 || (groups[groupIndex]?.events.length ?? 0) > 0;
}

/** The first group of the run `runId` that continues at `groupIndex`. */
function runStartGroupIndex(
  groups: readonly ChatEventGroup[],
  groupIndex: number,
  runId: string | undefined,
): number {
  let startIndex = groupIndex;
  while (
    runId !== undefined &&
    startIndex > 0 &&
    groups[startIndex - 1]?.events.some((event) => {
      return event.runId === runId;
    })
  ) {
    startIndex--;
  }
  return startIndex;
}

/**
 * The start index that shows `slotCount` window slots before `endIndex`. A
 * window opens at the start of a run, so a visible answer keeps its prompt.
 */
function renderWindowStartIndexBefore(
  groups: readonly ChatEventGroup[],
  endIndex: number,
  slotCount: number,
): number {
  let slots = 0;
  for (
    let groupIndex = Math.min(endIndex, groups.length) - 1;
    groupIndex >= 0;
    groupIndex--
  ) {
    if (takesRenderWindowSlot(groups, groupIndex)) {
      slots++;
      if (slots >= slotCount) {
        const group = groups[groupIndex];
        return runStartGroupIndex(
          groups,
          groupIndex,
          group === undefined ? undefined : firstRunIdForGroup(group),
        );
      }
    }
  }
  return 0;
}

function renderWindowStartIndex(
  groups: readonly ChatEventGroup[],
  cursorGroupId: string | null,
): number {
  let cursorGroupIndex =
    cursorGroupId === null
      ? -1
      : groups.findIndex((group) => {
          return group.beginEventId === cursorGroupId;
        });
  if (cursorGroupIndex === -1) {
    return renderWindowStartIndexBefore(
      groups,
      groups.length,
      INITIAL_RENDER_GROUP_COUNT,
    );
  }
  while (!takesRenderWindowSlot(groups, cursorGroupIndex)) {
    cursorGroupIndex--;
  }
  return cursorGroupIndex;
}

function previousRenderWindowStartIndex(
  groups: readonly ChatEventGroup[],
  currentStartGroupIndex: number,
): number {
  return renderWindowStartIndexBefore(
    groups,
    currentStartGroupIndex,
    RENDER_GROUP_LOAD_INCREMENT,
  );
}

function eventRunStartIndex(
  groups: readonly ChatEventGroup[],
  eventId: string,
): number | null {
  const targetGroupIndex = groups.findIndex((group) => {
    return group.events.some((event) => {
      return event.id === eventId;
    });
  });
  if (targetGroupIndex === -1) {
    return null;
  }
  const targetRunId = groups[targetGroupIndex]?.events.find((event) => {
    return event.id === eventId;
  })?.runId;
  return runStartGroupIndex(groups, targetGroupIndex, targetRunId);
}

function scrollTargetStartIndex(
  groups: readonly ChatEventGroup[],
  position: ThreadScrollPosition | null,
): number | null {
  return position === null
    ? null
    : eventRunStartIndex(groups, position.targetEventId);
}

interface ChatRenderWindowOptions {
  readonly threadId: string;
  readonly syncRun$: Command<void, [boolean]>;
  readonly allSemanticChatGroups$: Computed<ChatEventGroup[]>;
  readonly threadScrollPosition$: Computed<ThreadScrollPosition | null>;
  readonly eventRenderResources$: Computed<ChatEventRenderResources>;
  readonly ensureUserMessageDocuments$: Command<void, [readonly ChatEvent[]]>;
  readonly ensureEventTrees$: Command<
    Promise<void>,
    [readonly ChatEvent[], AbortSignal]
  >;
  readonly diagramCodesForEvents$: Command<
    readonly string[],
    [readonly ChatEvent[]]
  >;
  readonly mermaidDiagrams: MermaidDiagramRegistry;
  readonly syncVisibleRunUsage$: ReturnType<
    typeof createChatRunUsageSignals
  >["syncVisibleRuns$"];
  readonly initialEventsReady$: State<boolean>;
}

interface PreloadPreviousRenderWindowOptions {
  readonly virtualRange$: ReturnType<typeof createTranscriptPages>["range$"];
  readonly cursorGroupId$: State<string | null>;
  readonly allSemanticChatGroups$: Computed<ChatEventGroup[]>;
  readonly ensureVisibleEventTrees$: Command<
    Promise<void>,
    [boolean, AbortSignal]
  >;
}

function createPreloadPreviousRenderWindowForEvent({
  virtualRange$,
  cursorGroupId$,
  allSemanticChatGroups$,
  ensureVisibleEventTrees$,
}: PreloadPreviousRenderWindowOptions): Command<
  Promise<void>,
  [string, AbortSignal]
> {
  return command(
    async (
      { get, set },
      eventId: string,
      signal: AbortSignal,
    ): Promise<void> => {
      const groups = get(allSemanticChatGroups$);
      signal.throwIfAborted();
      if (get(virtualRange$)) {
        return;
      }
      const targetStartIndex = eventRunStartIndex(groups, eventId);
      if (targetStartIndex === null) {
        return;
      }
      const preloadStartIndex = previousRenderWindowStartIndex(
        groups,
        targetStartIndex,
      );
      const requestedStartIndex = renderWindowStartIndex(
        groups,
        get(cursorGroupId$),
      );
      const nextStartIndex = Math.min(requestedStartIndex, preloadStartIndex);
      if (nextStartIndex < requestedStartIndex) {
        set(cursorGroupId$, groups[nextStartIndex]?.beginEventId ?? null);
      }
      // Locator jumps need stable content above the destination before their
      // smooth-scroll request commits. Persist this one-time expansion in the
      // cursor instead of deriving it from every live scroll position.
      await set(ensureVisibleEventTrees$, false, signal);
    },
  );
}

/**
 * Prepare visible user-message references and rich content, then prewarm its
 * diagram layout before callers restore scroll positions. The view reads the
 * same layout computeds; only mounted image refs own object URLs.
 */
function createEnsureVisibleEventTrees({
  threadId,
  visibleChatGroups$,
  ensureUserMessageDocuments$,
  ensureEventTrees$,
  diagramCodesForEvents$,
  mermaidDiagrams,
  syncVisibleRunUsage$,
  publishRows$,
  initialEventsReady$,
}: {
  readonly threadId: string;
  readonly visibleChatGroups$: Computed<ChatEventGroup[]>;
  readonly ensureUserMessageDocuments$: ChatRenderWindowOptions["ensureUserMessageDocuments$"];
  readonly ensureEventTrees$: ChatRenderWindowOptions["ensureEventTrees$"];
  readonly diagramCodesForEvents$: ChatRenderWindowOptions["diagramCodesForEvents$"];
  readonly mermaidDiagrams: MermaidDiagramRegistry;
  readonly syncVisibleRunUsage$: ChatRenderWindowOptions["syncVisibleRunUsage$"];
  readonly publishRows$: Command<Promise<void>, [AbortSignal]>;
  readonly initialEventsReady$: State<boolean>;
}): Command<Promise<void>, [boolean, AbortSignal]> {
  return command(
    async (
      { get, set },
      revealPreparedEvents: boolean,
      signal: AbortSignal,
    ): Promise<void> => {
      const groups = get(visibleChatGroups$);
      signal.throwIfAborted();
      set(syncVisibleRunUsage$, groups);
      detach(
        set(reloadThreadGit$, threadId, signal),
        Reason.Daemon,
        "Refresh project Git status",
      );
      // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].userMessageRenderDocument.voicePlayer.elapsed$
      const visibleEvents = groups.flatMap((group) => {
        return group.events;
      });
      await set(ensureEventTrees$, visibleEvents, signal);
      signal.throwIfAborted();
      set(ensureUserMessageDocuments$, visibleEvents);
      // Rows reflect the window once its bodies are parsed; diagram layout
      // below does not change them.
      const aligned = set(publishRows$, signal);
      if (revealPreparedEvents) {
        set(initialEventsReady$, true);
      }
      await Promise.all([
        aligned,
        set(
          prewarmMermaidDiagrams$,
          mermaidDiagrams,
          set(diagramCodesForEvents$, visibleEvents),
          signal,
        ),
      ]);
    },
  );
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.groupForEvent$.result.question.grant.duration$
function createChatRenderWindow({
  threadId,
  syncRun$,
  allSemanticChatGroups$,
  threadScrollPosition$,
  eventRenderResources$,
  ensureUserMessageDocuments$,
  ensureEventTrees$,
  diagramCodesForEvents$,
  mermaidDiagrams,
  syncVisibleRunUsage$,
  initialEventsReady$,
}: ChatRenderWindowOptions) {
  // The earliest group loaded above the default window. The panel lives while
  // its pane shows this thread; a later visit restores from the reading
  // position alone.
  const cursorGroupId$ = state<string | null>(null);
  const transcriptWindow = createTranscriptWindow(
    allSemanticChatGroups$,
    threadScrollPosition$,
  );
  const pageByEvent$ = computed((get) => {
    return get(transcriptWindow.index$)?.pageByEvent;
  });
  const includesTail$ = computed((get) => {
    const range = get(transcriptWindow.range$);
    return !range || range.end === get(allSemanticChatGroups$).length;
  });
  const windowStart$ = computed((get) => {
    const groups = get(allSemanticChatGroups$);
    const start = renderWindowStartIndex(groups, get(cursorGroupId$));
    if (start === 0) {
      return 0;
    }
    const target = scrollTargetStartIndex(groups, get(threadScrollPosition$));
    return target === null ? start : Math.min(start, target);
  });
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].question.grant.duration$
  const visibleChatGroups$ = computed((get): ChatEventGroup[] => {
    const groups = get(allSemanticChatGroups$);
    const range = get(transcriptWindow.range$);
    if (range) {
      return groups.slice(range.start, range.end);
    }
    const start = get(windowStart$);
    return start === 0 ? groups : groups.slice(start);
  });
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].question.grant.duration$
  const renderedVisibleChatGroups$ = computed((get) => {
    return renderChatGroups(
      // Semantic grouping separates the queue before the window is sliced.
      get(visibleChatGroups$).filter((group) => {
        return !group.events[0]?.isQueued;
      }),
      get(eventRenderResources$),
    );
  });
  const { visibleRows$, syncVisibleRows$ } = createChatThreadRows({
    syncRun$,
    includesTail$,
    hasLaterReply$: transcriptWindow.hasLaterReply$,
    pageByEvent$,
    renderedGroups$: renderedVisibleChatGroups$,
    threadScrollPosition$,
  });

  const transcriptPages = createTranscriptPages(
    transcriptWindow,
    visibleRows$,
    syncVisibleRows$,
    threadScrollPosition$,
  );

  /**
   * Prepares resources for every event currently in the render window. Every
   * write that can grow the window or change what it holds runs this
   * afterwards: the event sync, the load-more cursor, and the scroll position
   * commands. Parsing stays command-driven — reading the window never parses.
   */
  const ensureVisibleEventTrees$ = createEnsureVisibleEventTrees({
    threadId,
    visibleChatGroups$,
    ensureUserMessageDocuments$,
    ensureEventTrees$,
    diagramCodesForEvents$,
    mermaidDiagrams,
    syncVisibleRunUsage$,
    publishRows$: transcriptPages.publishRows$,
    initialEventsReady$,
  });

  const preloadPreviousRenderWindowForEvent$ =
    createPreloadPreviousRenderWindowForEvent({
      virtualRange$: transcriptPages.range$,
      cursorGroupId$,
      allSemanticChatGroups$,
      ensureVisibleEventTrees$,
    });

  const loadMoreRenderedChatGroups$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<boolean> => {
      const groups = get(allSemanticChatGroups$);
      signal.throwIfAborted();
      if (get(transcriptPages.range$)) {
        if (!set(transcriptPages.fillViewport$)) {
          return false;
        }
        await set(ensureVisibleEventTrees$, false, signal);
        return true;
      }
      const startIndex = get(windowStart$);
      const nextStartIndex = previousRenderWindowStartIndex(groups, startIndex);
      if (nextStartIndex === startIndex) {
        return false;
      }
      set(cursorGroupId$, groups[nextStartIndex]?.beginEventId ?? null);
      // The newly revealed groups need trees before the prepend renders, so
      // the caller's scroll restoration lands on the final layout.
      await set(ensureVisibleEventTrees$, false, signal);
      return true;
    },
  );

  return {
    transcriptPages,
    groupForEvent$: transcriptWindow.groupForEvent$,
    pageByEvent$,
    visibleRows$,
    syncVisibleRows$,
    ensureVisibleEventTrees$,
    preloadPreviousRenderWindowForEvent$,
    loadMoreRenderedChatGroups$,
  };
}

function createEnsureVisibleEventTreesAfterScroll(
  ensureVisibleEventTrees$: Command<Promise<void>, [boolean, AbortSignal]>,
  rangePrepared$: Computed<boolean>,
): Command<Promise<void>, [AbortSignal]> {
  return command(async ({ get, set }, signal: AbortSignal): Promise<void> => {
    if (get(rangePrepared$)) {
      return;
    }
    await set(ensureVisibleEventTrees$, false, signal);
  });
}

const onWorkflowsChanged$ = command(
  async ({ set }, signal: AbortSignal): Promise<boolean> => {
    await set(reloadMountedComposerWorkflows$, signal);
    return false;
  },
);

function createArtifactRealtimeHandlers(messages: RunTrackingDeps["messages"]) {
  const onArtifactCatalogChanged$ = command(({ set }, signal: AbortSignal) => {
    set(messages.cardArtifactDetails.restartRequests$, signal);
    set(messages.resourceCatalog.reload$);
    set(messages.refreshArtifactPreviews$);
    return Promise.resolve(false);
  });
  const onArtifactsChanged$ = command(({ set }) => {
    set(messages.resourceCatalog.reloadSelectedArtifactDetail$);
    set(messages.refreshArtifactPreviews$);
    return Promise.resolve(false);
  });
  return { onArtifactCatalogChanged$, onArtifactsChanged$ };
}

function createRunTracking({
  threadId,
  messages,
  subscribeSessionOutput$,
  subscribeThinkingSummaries$,
}: RunTrackingDeps) {
  const artifactHandlers = createArtifactRealtimeHandlers(messages);

  const subscribeChatThread$ = command(async ({ set }, signal: AbortSignal) => {
    L.debug("subscribeChatThread$ start", { threadId });
    detach(
      set(messages.agentActivity.setup$, messages.syncVisibleRows$, signal),
      Reason.Daemon,
      "Track thread agent activity",
    );
    set(messages.cardArtifactDetails.restartRequests$, signal);
    await set(messages.setup$, signal);
    signal.throwIfAborted();

    set(messages.subscribeBrowserSessions$, signal);
    set(subscribeSessionOutput$, signal);
    set(subscribeThinkingSummaries$, signal);
    set(
      subscribeChatThreadRealtime$,
      {
        threadId,
        invalidations: {
          usage: [messages.reloadUsage$],
        },
        handlers: {
          ...artifactHandlers,
          onWorkflowsChanged$,
        },
      },
      signal,
    );

    L.debug("subscribeChatThread$ catchup start", { threadId });
    await Promise.all([
      set(reloadMountedComposerWorkflows$, signal),
      set(messages.catchUp$, signal),
    ]);
    signal.throwIfAborted();
    L.debug("subscribeChatThread$ catchup done", { threadId });
  });

  return { subscribeChatThread$ };
}

// ---------------------------------------------------------------------------
// Sub-factory: sendMessage command
// ---------------------------------------------------------------------------

interface MessageCommandsDeps {
  readonly threadId: string;
  readonly modelSelectionForSend$: Command<
    Promise<ModelSelectionForSend>,
    [AbortSignal]
  >;
  readonly draft: DraftSignals;
  readonly cancelDraftSync$: Command<void, []>;
  readonly flushDraftClear$: Command<
    Promise<void>,
    [Promise<void>, AbortSignal]
  >;
  readonly sendEvent$: ChatEventSignals["sendEvent$"];
  readonly queuedEvents$: ChatEventSignals["queuedEvents$"];
  readonly liveRunIds$: ChatEventSignals["liveRunIds$"];
  readonly onOptimisticSend?: (submission: ComposerSubmission) => void;
}

function createThreadSubmitMessageSignal({
  threadId,
  modelSelectionForSend$,
  draft,
  cancelDraftSync$,
  flushDraftClear$,
  sendEvent$,
  onOptimisticSend,
}: MessageCommandsDeps) {
  const optimisticCreateUnsettled$ =
    optimisticChatThreadCreateUnsettled(threadId);
  return command(
    async (
      { get, set },
      action: ComposerSubmissionAction,
      submission: ComposerSubmission,
      signal: AbortSignal,
    ): Promise<boolean> => {
      if (action === "send") {
        L.debug("sendMessage$ start", {
          threadId,
          promptLen: submission.prompt.length,
        });
      }
      if (get(optimisticCreateUnsettled$)) {
        if (action === "queue") {
          L.debug("queueMessage$ optimistic thread create unsettled, abort", {
            threadId,
          });
        }
        return false;
      }
      const modelSelection = await set(modelSelectionForSend$, signal);
      signal.throwIfAborted();

      // A run takes its feature snapshot before uploads settle. Queuing only
      // needs it when a message is ready, after waiting for attachments.
      const runFeatures =
        action === "send" ? await get(featureSwitches$) : null;
      signal.throwIfAborted();
      const result = await set(
        prepareUserMessageFromDraft$,
        draft,
        submission.prompt,
        signal,
      );
      if (!result) {
        if (action === "send") {
          signal.throwIfAborted();
          L.debug("sendMessage$ prepare returned null, abort", { threadId });
        }
        return false;
      }
      signal.throwIfAborted();
      const features = runFeatures ?? (await get(featureSwitches$));
      signal.throwIfAborted();
      const document = submission.editorDocument.toMessageDocument({
        attachments: result.attachments,
      });
      const userMessage = document ? trimUserMessageForSend(document) : null;
      if (!userMessage) {
        throw new Error("Failed to serialize user message");
      }
      const suggestionDirection = get(draft.suggestionDirection$);
      set(cancelDraftSync$);
      set(draft.clear$);
      const runOptions = runOptionsFromModelProviderSelection(
        modelSelection.selection,
      );
      const sent = set(
        sendEvent$,
        {
          kind: "input",
          delivery: action === "queue" ? "queue" : "run",
          suggestionDirection,
          prompt: result.prompt,
          hasTextContent: result.hasTextContent,
          userMessage,
          selectedModel: modelSelection.selection.selectedModel,
          ...(runOptions === undefined ? {} : { runOptions }),
          ...(features[FeatureSwitchKey.RealAgentInPreview]
            ? { realAgentInPreview: true }
            : {}),
          ...(onOptimisticSend
            ? {
                onOptimisticSend: () => {
                  onOptimisticSend(submission);
                },
              }
            : {}),
        },
        signal,
      );
      await Promise.all([sent, set(flushDraftClear$, sent, signal)]);
      signal.throwIfAborted();
      if (action === "send") {
        L.debug("sendMessage$ POST accepted", { threadId });
      }
      return true;
    },
  );
}

function createSkipAutomationEvent({
  queuedEvents$,
  sendEvent$,
}: MessageCommandsDeps) {
  return command(
    async (
      { get, set },
      eventId: string,
      signal: AbortSignal,
    ): Promise<void> => {
      const event = get(queuedEvents$).find((candidate) => {
        return candidate.id === eventId;
      });
      if (!event) {
        return;
      }

      await set(
        sendEvent$,
        {
          kind: "revoke",
          revokesEventId: event.id,
        },
        signal,
      );
      signal.throwIfAborted();
    },
  );
}

function createThreadMessageActions(deps: MessageCommandsDeps) {
  return {
    submitMessage$: createThreadSubmitMessageSignal(deps),
    skipAutomationEvent$: createSkipAutomationEvent(deps),
    cancelRun$: createInterruptLiveRuns(deps),
  };
}

/** Stop interrupts live runs only. Skipping an automation is a separate action. */
function createInterruptLiveRuns({
  threadId,
  liveRunIds$,
  sendEvent$,
}: MessageCommandsDeps) {
  const optimisticCreateUnsettled$ =
    optimisticChatThreadCreateUnsettled(threadId);
  return command(async ({ get, set }, signal: AbortSignal): Promise<void> => {
    if (get(optimisticCreateUnsettled$)) {
      L.debug("cancelRun$ optimistic thread create unsettled, skip", {
        threadId,
      });
      return;
    }
    await Promise.all(
      get(liveRunIds$).map((runId) => {
        return set(
          sendEvent$,
          {
            kind: "interrupt",
            interruptsRunId: runId,
          },
          signal,
        );
      }),
    );
    signal.throwIfAborted();
  });
}

// ---------------------------------------------------------------------------
// Sub-factory: thinking indicator
// ---------------------------------------------------------------------------

function createThinkingIndicatorSignals() {
  const thinkingPhrase$ = computed((get) => {
    get(locale$);
    return i18n.t(($) => {
      return $.chat.run.thinking.default;
    });
  });
  return { thinkingPhrase$ };
}

// ---------------------------------------------------------------------------
// Factory: createChatPanelSignals
// ---------------------------------------------------------------------------

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.visibleRows$.result[].model$.result.group.question.grant.duration$
function publicChatThreadEventSignals(events: MessageListSignals) {
  return {
    agentActivity: events.agentActivity,
    latestRunFinishCreatedAt$: events.latestRunFinishCreatedAt$,
    visibleRows$: events.visibleRows$,
    transcriptPages: events.transcriptPages,
    visibleRunUsageSignals$: events.visibleRunUsageSignals$,
    initialEventsReady$: events.initialEventsReady$,
    assistantErrorRecovery$: events.assistantErrorRecovery$,
    assistantErrorRecoveryEventId$: events.assistantErrorRecoveryEventId$,
    retryAssistantError$: events.retryAssistantError$,
    resetCodexSubscriptionAndRetry$: events.resetCodexSubscriptionAndRetry$,
    imageNavigation: events.imageNavigation,
    cardInputReceipts$: events.cardInputReceipts$,
    cardArtifactDetails: events.cardArtifactDetails,
    hasEvents$: events.hasEvents$,
    thinkingIndicatorsShown$: events.thinkingIndicatorsShown$,
    runFinished$: events.runFinished$,
    donePhrase$: events.donePhrase$,
    loadEarlierGroupsAfterScroll$: events.loadEarlierGroupsAfterScroll$,
  };
}

interface CreateChatThreadComposerSignalsOptions {
  readonly chatEvents: ChatEventSignals;
  readonly draft: DraftSignals;
  readonly loadDraft$: Command<Promise<void>, [AbortSignal]>;
  readonly queueDraftSync$: Command<Promise<void>, [AbortSignal]>;
  readonly modelSelection: ReturnType<typeof createModelSelection>;
  readonly messageActions: ReturnType<typeof createThreadMessageActions>;
  /** Writes in a dialog over another page rather than under the thread. */
  readonly inPlace: boolean;
  readonly followup: ThreadFollowupSignals;
}

interface ChatThreadComposerContext {
  readonly threadMeta$: Computed<ThreadMeta | null>;
  /** A dialog composer that leaves the thread's saved draft untouched. */
  readonly inPlace?: boolean;
  readonly onOptimisticSend?: (submission: ComposerSubmission) => void;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.create.imageSize$
function createChatThreadComposerSignals(
  options: CreateChatThreadComposerSignalsOptions,
): ComposerSignals {
  const { modelSelection, messageActions } = options;
  const composerModelSelection$ = computed(
    async (get): Promise<ModelProviderSelection> => {
      // Both mounted computations refresh together when the identity changes.
      const [selectedModel, codexServiceTier] = await Promise.all([
        get(modelSelection.effectiveSelectedModel$),
        get(modelSelection.codexServiceTier$),
      ]);
      return {
        selectedModel,
        codexServiceTier,
        modelSettings: get(modelSelection.modelSettings$),
      };
    },
  );
  return createComposerSignals({
    draft: {
      signals: options.draft,
      load$: options.loadDraft$,
      save$: options.queueDraftSync$,
    },
    eventSignals: options.chatEvents,
    followup: options.followup,
    threadId: options.chatEvents.threadId,
    voiceDraftTarget: `thread:${options.chatEvents.threadId}`,
    singleLineOnMobile: true,
    forwardComposer: options.inPlace,
    modelSelection$: composerModelSelection$,
    selectedModelOauthAvailable$: modelSelection.selectedModelOauthAvailable$,
    setModelSelection$: modelSelection.setModelSelection$,
    configureSelectedModel$: modelSelection.configureSelectedModel$,
    submitMessage$: messageActions.submitMessage$,
    cancelRun$: messageActions.cancelRun$,
    removeAutomationEvent$: messageActions.skipAutomationEvent$,
  });
}

// A draft handoff owns a finite load/save before the destination page mounts.
// A previous save can fail after finish cleared its merge marker, so absence
// of that marker is not proof that the installed handoff reached storage.
export const resumeThreadDraftHandoff$ = command(
  async ({ get, set }, threadId: string, signal: AbortSignal) => {
    const { draft, persistence$ } = set(ensureThreadDraft$, threadId);
    const persistence = get(persistence$);
    const handoff = get(draft.composerDraftHandoff$);
    if (handoff) {
      await set(persistence.loadDraft$, signal);
    } else {
      await set(draft.reconcileComposerDraft$, signal);
      await set(persistence.queueDraftSync$, signal);
    }
  },
);

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.create.imageSize$
function createThreadComposerSignalsWithContext(
  threadId: string,
  chatEvents: ChatEventSignals,
  context: ChatThreadComposerContext,
  draft: DraftSignals,
  persistence?: ThreadDraftPersistence,
): ComposerSignals {
  const modelSelection = createModelSelection(threadId, context.threadMeta$);
  const modelSelectionForSend$ = createModelSelectionForSend(modelSelection);
  const { queueDraftSync$, cancelDraftSync$, flushDraftClear$, loadDraft$ } =
    persistence ?? {
      queueDraftSync$: noOpComposerDraftAction$,
      cancelDraftSync$: command(() => {
        return undefined;
      }),
      flushDraftClear$: command(
        (_context, sent: Promise<void>, signal: AbortSignal) => {
          signal.throwIfAborted();
          return sent;
        },
      ),
      loadDraft$: noOpComposerDraftAction$,
    };
  const messageActions = createThreadMessageActions({
    threadId,
    modelSelectionForSend$,
    queuedEvents$: chatEvents.queuedEvents$,
    liveRunIds$: chatEvents.liveRunIds$,
    draft,
    onOptimisticSend: context.onOptimisticSend,
    cancelDraftSync$,
    flushDraftClear$,
    sendEvent$: chatEvents.sendEvent$,
  });
  return createChatThreadComposerSignals({
    chatEvents,
    draft,
    loadDraft$,
    queueDraftSync$,
    modelSelection,
    messageActions,
    // A dialog composer opens with its own prepared draft, so it does not
    // request the thread's follow-up.
    followup:
      context.inPlace === true
        ? noThreadFollowup()
        : createThreadFollowupSignals(
            threadId,
            chatEvents,
            context.threadMeta$,
          ),
    inPlace: context.inPlace === true,
  });
}

/**
 * Forks a passage into a new Chat with the default executor.
 */
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.prepare$.result.composer.create.imageSize$
const createChatForwardComposerSignals: ChatForwardComposerFactory = (
  target: ChatForwardTarget,
  forward: ChatForwardContext,
  onOptimisticSend: () => void,
  projectId?: string,
) => {
  const composer = createForwardChatComposerSignals(
    forward,
    onOptimisticSend,
    projectId,
  );
  const prepare$ = command(
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.composer.create.imageSize$
    ({ set }, signal: AbortSignal): ChatForwardComposerState => {
      signal.throwIfAborted();
      set(composer.setup$, signal);
      if ("quote" in forward) {
        set(composer.feedback.add$, forward);
      }
      return { target, composer };
    },
  );
  return { prepare$ };
};

/**
 * A dialog composer that replies in an existing thread from another page. It
 * catches up the thread's events so the member can join running work there,
 * and it leaves that thread's saved draft untouched.
 */
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.composer.create.imageSize$
export function createInPlaceThreadComposerSignals(
  threadId: string,
  onOptimisticSend: (submission: ComposerSubmission) => void,
) {
  const chatEvents = createChatEventSignals(threadId);
  const composer = createThreadComposerSignalsWithContext(
    threadId,
    chatEvents,
    {
      threadMeta$: createThreadMeta(threadId),
      onOptimisticSend,
      inPlace: true,
    },
    createDraftSignals(),
  );
  const setup$ = command(async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(composer.setup$, signal);
    await set(chatEvents.setup$, signal);
    await set(chatEvents.catchUp$, signal);
    signal.throwIfAborted();
  });
  return { composer, setup$ };
}

/**
 * Creates the complete signal graph of one chat panel. The graph carries no
 * AbortSignal, so a pane can derive it from the thread it shows.
 */
function publicChatThreadScrollSignals(scroll: ChatThreadScrollSignals) {
  return {
    scrollContainerOnRef$: scroll.scrollContainerOnRef$,
    scrollContentOnRef$: scroll.scrollContentOnRef$,
    scrollContainer$: scroll.scrollContainer$,
    threadScrollPosition$: scroll.threadScrollPosition$,
    awayFromBottom$: scroll.awayFromBottom$,
    scrollToTop$: scroll.scrollToTop$,
    scrollToBottom$: scroll.scrollToBottom$,
    restoreScrollPosition$: scroll.restoreScrollPosition$,
    restoreScrollPositionForLayout$: scroll.restoreScrollPositionForLayout$,
    hasPreservedHiddenLayout$: scroll.hasPreservedHiddenLayout$,
    preserveHiddenLayout$: scroll.preserveHiddenLayout$,
    restoreHiddenLayout$: scroll.restoreHiddenLayout$,
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.responseFeedback.draft$
export function createChatPanelSignals(
  threadId: string,
  draft: DraftSignals,
  persistence: ThreadDraftPersistence,
): ChatPanelSignals {
  const chatEvents = createChatEventSignals(threadId);
  const threadMeta$ = createThreadMeta(threadId);
  const optimisticCreateUnsettled$ =
    optimisticChatThreadCreateUnsettled(threadId);
  const threadMetadata = createThreadMetadata(threadMeta$);
  const sessionOutput = createSessionOutputStreamSignals(threadId, chatEvents);
  const activity = createThreadActivitySummarySignals(
    threadId,
    chatEvents,
    threadMeta$,
  );
  const container = createChatThreadContainerSignals();
  const composer = createThreadComposerSignalsWithContext(
    threadId,
    chatEvents,
    { threadMeta$ },
    draft,
    persistence,
  );
  const messages = createChatThreadMessagePipeline({
    chatActionContext: {
      threadId,
      gmailActionsEnabled: true,
    },
    chatEvents,
    activity,
    prefillComposer$: composer.editor.replacePromptText$,
  });
  const feedback = createChatThreadFeedbackSignals(
    threadId,
    composer.feedback,
    messages.scroll.isProgrammaticScrollEvent$,
    createChatForwardComposerSignals,
  );
  const sharing = createChatThreadSharingSignals(
    threadId,
    messages.scroll,
    messages.allSemanticChatGroups$,
    messages.pageByEvent$,
    feedback.close$,
  );
  const locator = createChatConversationLocatorSignals({
    threadId,
    scrollContainer$: messages.scroll.scrollContainer$,
    allSemanticChatGroups$: messages.allSemanticChatGroups$,
    scrollToEvent$: messages.scroll.scrollToEvent$,
  });
  const runTracking = createRunTracking({
    threadId,
    messages,
    subscribeThinkingSummaries$: activity.subscribe$,
    subscribeSessionOutput$: sessionOutput.subscribe$,
  });
  const relations = createChatRelationSignals(threadId, messages);
  return {
    threadId,
    threadMeta$,
    optimisticCreateUnsettled$,
    ...threadMetadata,
    ...publicChatThreadScrollSignals(messages.scroll),
    composerLayoutOnRef$: createChatComposerLayoutOnRef(
      composer.editor.editor,
      messages.scroll.restoreScrollPosition$,
    ),
    ...container,
    composer,
    feedback,
    responseFeedback: createChatResponseFeedbackSignals(
      threadId,
      chatEvents.newResponseRunIds$,
    ),
    sharing,
    pin: createChatThreadPinSignals(threadId, threadMeta$),
    locator,
    resources: createChatResourceSignals(
      messages.resourceCatalog,
      messages.initialEventsReady$,
      relations,
    ),
    relations,
    copyEvent$,
    ...publicChatThreadEventSignals(messages),
    subscribeChatThread$: runTracking.subscribeChatThread$,
    markThreadReadIfNeeded$: messages.markThreadReadIfNeeded$,
    ...createThinkingIndicatorSignals(),
  };
}
