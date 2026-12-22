import { christmasContract } from "@okouai/api-contracts/client/christmas";
import { accept } from "../../lib/accept.ts";
import { suggestionFeedbacks } from "@okouai/api-contracts/contracts/suggestion-context";
import type {
  ChatThreadWorkspace,
  GenerationTemplateRequest,
  ResolvedAttachFile,
  UserMessageDocument,
  UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { V2ModelsResponse } from "@okouai/api-contracts/contracts/models";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { nowDate } from "../../lib/time.ts";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { findUserModel, userModels$ } from "../external/user-models.ts";
import { logger } from "../log.ts";
import {
  type WorkspaceDraftEntry,
  clearComposerDraft$,
  ensureDraft$,
} from "../okou-page/workspace-draft.ts";
import {
  talkDraft$,
  type DraftSignals,
  type ChatAttachment,
  type PendingThreadIdentity,
} from "../okou-page/chat-draft.ts";
import { chatPageModelSelection$ } from "../okou-page/chat-page.ts";
import {
  isServiceTierAvailableForSelection,
  resolveDefaultModelSelection,
} from "../okou-page/model-default-selection.ts";
import { selectedModelAvailable$ } from "../okou-page/model-first-personal-oauth.ts";
import { requestedNewThreadReasoningEffort } from "../okou-page/model-reasoning-effort.ts";
import {
  textToMessageDocument,
  trimUserMessageForSend,
  type EditorDocumentSnapshot,
} from "../okou-page/user-message-document-codec.ts";
import { detachedNavigateTo$, searchParams$ } from "../route.ts";
import { beginThreadCreation$ } from "./chat-thread-creation.ts";
import { createNewThreadRecord, sendRawEvent$ } from "./send-raw-event.ts";
import { sendChatEvent } from "./chat-event-api.ts";
import type { ChatForwardContext } from "./chat-forward.ts";
import { registerOptimisticChatThreadEvent$ } from "./chat-thread-event-sourcing.ts";
import {
  apiServiceTierFromSelection,
  runOptionsFromModelProviderSelection,
  withSelectedModelAnnotation,
} from "./model-selection-request.ts";
import {
  appendOptimisticChatEvent$,
  createOptimisticChatEventEntry,
  type OptimisticChatEventInput,
} from "./optimistic-chat-events.ts";
import { prepareUserMessageFromDraft$ } from "./resolve-draft-attachments.ts";

const SIDEBAR_PARAM = "sidebar";
const PWA_COMPOSE_PARAM = "compose";

const L = logger("NewChatThread");

interface SendNewThreadMessageRequest {
  christmasTask?: number;
  /** A prepared title skips automatic title generation. */
  title?: string;
  /** The Project the new thread starts in. */
  projectId?: string;
  draft?: DraftSignals;
  /** Send from an isolated draft without clearing the Agent's saved composer. */
  preserveWorkspaceDraft?: boolean;
  prompt: string;
  /** Undefined uses the composer selection; null resolves the member default. */
  modelSelection?: ModelProviderSelection | null;
  generationTemplate?: GenerationTemplateRequest;
  generationTemplateTitleSnapshot?: string;
  editorDocument?: EditorDocumentSnapshot;
  routeSearchParams?: URLSearchParams;
  forward?: ChatForwardContext;
  /** Runs once the new thread is published, before its send is confirmed. */
  onOptimisticSend?: (threadId: string) => void;
  workspace?: ChatThreadWorkspace;
}

interface PreparedNewThreadPayload {
  prompt: string;
  attachments: ResolvedAttachFile[] | undefined;
  hasTextContent: boolean;
}

function userMessageForNewThread(
  request: SendNewThreadMessageRequest,
  prepared: PreparedNewThreadPayload,
): UserMessageInputDocument {
  const generationTemplate = request.generationTemplate;
  if (
    generationTemplate &&
    !request.editorDocument &&
    !request.generationTemplateTitleSnapshot
  ) {
    throw new Error("User-message template title snapshot is required");
  }
  const userMessage = request.editorDocument
    ? request.editorDocument.toMessageDocument({
        attachments: prepared.attachments,
      })
    : textToMessageDocument(
        prepared.prompt,
        generationTemplate && request.generationTemplateTitleSnapshot
          ? {
              titleSnapshot: request.generationTemplateTitleSnapshot,
              template: generationTemplate,
            }
          : undefined,
        prepared.attachments,
      );
  const trimmedUserMessage = userMessage
    ? trimUserMessageForSend(userMessage)
    : null;
  if (!trimmedUserMessage) {
    throw new Error("Failed to serialize user message");
  }
  return trimmedUserMessage;
}

function createNewThreadOptimisticEventEntry({
  threadId,
  clientEventId,
  userMessage,
}: {
  threadId: string;
  clientEventId: string;
  userMessage: UserMessageDocument;
}): OptimisticChatEventInput {
  return {
    threadId,
    optimisticUserMessageAssociation: "run",
    event: {
      id: clientEventId,
      threadId,
      eventType: "input.prompt",
      content: null,
      userMessage,
      createdAt: nowDate().toISOString(),
    },
  };
}

function newThreadSendBody({
  threadId,
  clientEventId,
  prepared,
  modelSelection,
  realAgentInPreviewEnabled,
  userMessage,
  forward,
}: {
  threadId: string;
  clientEventId: string;
  prepared: PreparedNewThreadPayload;
  modelSelection: ModelProviderSelection;
  realAgentInPreviewEnabled: boolean;
  userMessage: UserMessageDocument;
  forward?: ChatForwardContext;
}) {
  const runOptions = runOptionsFromModelProviderSelection(modelSelection);
  return {
    prompt: prepared.prompt,
    threadId,
    hasTextContent: prepared.hasTextContent,
    clientEventId: clientEventId,
    ...(runOptions ? { runOptions } : {}),
    ...(realAgentInPreviewEnabled ? { realAgentInPreview: true } : {}),
    userMessage,
    ...(forward ? { sourceRunId: forward.runId } : {}),
    ...(forward && "forkEventId" in forward
      ? { sourceEventId: forward.forkEventId }
      : {}),
  };
}

function resolveNewThreadModelSelection(
  modelSelection: ModelProviderSelection | null,
  models: V2ModelsResponse,
): ModelProviderSelection | null {
  if (modelSelection) {
    return modelSelection.codexServiceTier !== undefined &&
      !isServiceTierAvailableForSelection({
        models,
        selectedModel: modelSelection.selectedModel,
        tier:
          modelSelection.codexServiceTier === "fast"
            ? "priority"
            : modelSelection.codexServiceTier,
      })
      ? { ...modelSelection, codexServiceTier: undefined }
      : modelSelection;
  }
  return resolveDefaultModelSelection(models);
}

const resolveNewThreadModelSelection$ = command(
  async (
    { get, set },
    override: ModelProviderSelection | null | undefined,
    signal: AbortSignal,
  ) => {
    const [modelSelection, models] = await Promise.all([
      override === undefined ? get(chatPageModelSelection$) : override,
      get(userModels$),
    ]);
    signal.throwIfAborted();
    const resolved = resolveNewThreadModelSelection(modelSelection, models);
    if (
      resolved &&
      (await set(selectedModelAvailable$, resolved.selectedModel, signal))
    ) {
      return { modelSelection: resolved, models };
    }
    toast.error(
      i18n.t(($) => {
        return $.chat.composer.selectedModelUnavailableToast;
      }),
    );
    return null;
  },
);

const routeMainChatThread$ = command(
  (
    { get, set },
    args: {
      readonly threadId: string;
      readonly searchParams?: URLSearchParams;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const next = new URLSearchParams(args.searchParams ?? get(searchParams$));
    if (next.get(SIDEBAR_PARAM) === args.threadId) {
      next.delete(SIDEBAR_PARAM);
    }
    // The mobile compose parameter applies only on the start page.
    next.delete(PWA_COMPOSE_PARAM);
    set(detachedNavigateTo$, "/chats/:threadId", {
      pathParams: { threadId: args.threadId },
      searchParams: next,
    });
  },
);

const mintNewThreadSubmission$ = command(
  (
    { set },
    request: Pick<
      SendNewThreadMessageRequest,
      "projectId" | "title" | "workspace"
    >,
    identity: Omit<PendingThreadIdentity, "intent">,
    submission: {
      readonly waitForCreation: boolean;
      readonly modelSelection: ModelProviderSelection;
      readonly userMessage: UserMessageDocument;
    },
    signal: AbortSignal,
  ): void => {
    signal.throwIfAborted();
    const { modelSelection, userMessage } = submission;
    if (submission.waitForCreation) {
      set(beginThreadCreation$, identity.threadId);
    }
    set(
      appendOptimisticChatEvent$,
      createOptimisticChatEventEntry(
        createNewThreadOptimisticEventEntry({
          threadId: identity.threadId,
          clientEventId: identity.clientEventId,
          userMessage,
        }),
      ),
    );
    L.debug("optimistic thread minted", {
      threadId: identity.threadId,
    });
    set(registerOptimisticChatThreadEvent$, {
      id: identity.chatThreadEventId,
      kind: "created",
      chatThreadId: identity.threadId,
      projectId: request.projectId,
      title: request.title ?? null,
      selectedModel: modelSelection.selectedModel,
      modelSettings: modelSelection.modelSettings ?? {},
      serviceTier: apiServiceTierFromSelection(modelSelection),
      workspace: request.workspace ?? null,
    });
  },
);

// A prepared quote carries its own persisted nonce. Routing defaults can change
// across reloads; the same saved user message must still reconcile one input.
async function customDirectionIdentity(intent: string) {
  const identities = await Promise.all(
    ["thread", "input", "created"].map(async (kind) => {
      const bytes = new Uint8Array(
        await crypto.subtle.digest(
          "SHA-256",
          new TextEncoder().encode(`suggestion:${kind}:${intent}`),
        ),
      ).slice(0, 16);
      bytes[6] = (bytes[6] & 0x0f) | 0x80;
      bytes[8] = (bytes[8] & 0x3f) | 0x80;
      const hex = Array.from(bytes)
        .map((byte) => {
          return byte.toString(16).padStart(2, "0");
        })
        .join("");
      return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
    }),
  );
  return {
    threadId: identities[0],
    clientEventId: identities[1],
    chatThreadEventId: identities[2],
  };
}

const reserveChristmasLaunch$ = command(
  async (
    { get },
    body: { threadId: string; eventId: string; task: number },
    signal: AbortSignal,
  ) => {
    const reservation = await accept(
      get(apiClient$)(christmasContract).reserve({
        body,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    return reservation.body.reserved;
  },
);

const reserveNewThreadSubmissionIdentity$ = command(
  async (
    { set },
    args: {
      readonly request: SendNewThreadMessageRequest;
      readonly draft: DraftSignals;
      readonly userMessage: UserMessageDocument;
      readonly modelSelection: ModelProviderSelection;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const { request, draft, userMessage, modelSelection } = args;
    const customDirection = suggestionFeedbacks(userMessage).length > 0;
    const identity = customDirection
      ? await customDirectionIdentity(
          JSON.stringify({
            userMessage: {
              ...userMessage,
              parts: userMessage.parts.filter((part) => {
                return part.type !== "model";
              }),
            },
          }),
        )
      : set(
          draft.reserveThreadIdentity$,
          JSON.stringify({
            projectId: request.projectId,
            title: request.title,
            userMessage,
            modelSelection,
            workspace: request.workspace,
          }),
        );
    signal.throwIfAborted();
    if (request.christmasTask !== undefined) {
      const reserved = await set(
        reserveChristmasLaunch$,
        {
          threadId: identity.threadId,
          eventId: identity.clientEventId,
          task: request.christmasTask,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!reserved) {
        return null;
      }
    }
    return { ...identity, customDirection };
  },
);

const clearSubmittedNewThreadDraft$ = command(
  async (
    { get, set },
    args: {
      readonly request: SendNewThreadMessageRequest;
      readonly draft: DraftSignals;
      readonly realtime: boolean;
      readonly submittedInput: string;
      readonly submittedDocument: EditorDocumentSnapshot | null;
      readonly submittedAttachments: readonly ChatAttachment[];
    },
    signal: AbortSignal,
  ) => {
    const { draft, request } = args;
    const unchanged =
      get(draft.input$) === args.submittedInput &&
      set(draft.readEditorDocument$) === args.submittedDocument &&
      get(draft.attachments$) === args.submittedAttachments;
    if (!unchanged) {
      return;
    }
    set(draft.clear$);
    if (!request.forward && !request.preserveWorkspaceDraft) {
      if (args.realtime) {
        const entry = await set(ensureDraft$, signal);
        set(entry.cancelDraftSync$);
        return entry;
      }
      await set(clearComposerDraft$, signal);
    }
    return undefined;
  },
);

function newThreadBody(
  request: SendNewThreadMessageRequest,
  identity: Pick<PendingThreadIdentity, "threadId" | "chatThreadEventId">,
  modelSelection: ModelProviderSelection,
  models: V2ModelsResponse,
) {
  const { selectedModel } = modelSelection;
  const selectedEffort = requestedNewThreadReasoningEffort(
    modelSelection,
    findUserModel(models, selectedModel),
  );
  return {
    projectId: request.projectId,
    clientThreadId: identity.threadId,
    eventId: identity.chatThreadEventId,
    model: selectedModel,
    serviceTier: apiServiceTierFromSelection(modelSelection),
    ...(selectedEffort === undefined
      ? {}
      : { reasoningEffort: selectedEffort }),
    ...(request.title ? { title: request.title } : {}),
    ...(request.workspace ? { workspace: request.workspace } : {}),
  };
}

function requiresThreadBeforeSend(
  request: SendNewThreadMessageRequest,
  customDirection: boolean,
): boolean {
  return Boolean(request.workspace || customDirection);
}

const flushNewThreadDraft$ = command(
  async (
    { set },
    cleared: Promise<WorkspaceDraftEntry | undefined>,
    sent: Promise<void>,
    signal: AbortSignal,
  ) => {
    const entry = await cleared;
    signal.throwIfAborted();
    if (entry) {
      await set(entry.flushDraftClear$, sent, signal);
    }
  },
);

const sendNewThreadMessage$ = command(
  async (
    { get, set },
    request: SendNewThreadMessageRequest,
    signal: AbortSignal,
  ): Promise<{
    readonly threadId: string;
    readonly sendResult: Promise<[void, void]>;
  } | null> => {
    const { prompt } = request;
    const draft = request.draft ?? get(talkDraft$);
    const direction = get(draft.suggestionDirection$);
    const submittedInput = get(draft.input$);
    const submittedDocument = set(draft.readEditorDocument$);
    const submittedAttachments = get(draft.attachments$);
    const resolved = await set(
      resolveNewThreadModelSelection$,
      request.modelSelection,
      signal,
    );
    if (!resolved) {
      return null;
    }
    const resolvedModelSelection = resolved.modelSelection;
    const prepared = await set(
      prepareUserMessageFromDraft$,
      draft,
      prompt,
      signal,
    );
    if (!prepared) {
      return null;
    }
    const features = await get(featureSwitches$);
    signal.throwIfAborted();
    const annotatedUserMessage = withSelectedModelAnnotation(
      userMessageForNewThread(request, prepared),
      resolvedModelSelection.selectedModel,
      apiServiceTierFromSelection(resolvedModelSelection) ?? undefined,
    );
    const identity = await set(
      reserveNewThreadSubmissionIdentity$,
      {
        request,
        draft,
        userMessage: annotatedUserMessage,
        modelSelection: resolvedModelSelection,
      },
      signal,
    );
    if (!identity) {
      return null;
    }
    const { threadId, clientEventId, chatThreadEventId, customDirection } =
      identity;
    const createClient = get(apiClient$);
    L.debug("sendNewThreadMessage$ POST chat-threads start", { threadId });
    const creation = newThreadBody(
      request,
      { threadId, chatThreadEventId },
      resolvedModelSelection,
      resolved.models,
    );
    const createFirst = requiresThreadBeforeSend(request, customDirection);
    // Workspaces and custom follow-ups require the Chat to
    // exist before publishing or clearing the composer.
    if (createFirst) {
      await createNewThreadRecord(createClient, creation, signal);
    }
    const sendBody = newThreadSendBody({
      threadId,
      clientEventId,
      prepared,
      modelSelection: resolvedModelSelection,
      realAgentInPreviewEnabled:
        features[FeatureSwitchKey.RealAgentInPreview] ?? false,
      userMessage: annotatedUserMessage,
      forward: request.forward,
    });
    // Custom follow-ups keep the complete composer and card until the input is
    // durably accepted. A failed or unknown delivery can replay the same IDs.
    if (customDirection) {
      await sendChatEvent(createClient, sendBody, signal, direction);
      signal.throwIfAborted();
    }
    set(
      mintNewThreadSubmission$,
      request,
      { threadId, clientEventId, chatThreadEventId },
      {
        waitForCreation:
          !createFirst && !!features[FeatureSwitchKey.RealtimeDrafts],
        modelSelection: resolvedModelSelection,
        userMessage: annotatedUserMessage,
      },
      signal,
    );
    request.onOptimisticSend?.(threadId);
    const cleared = set(
      clearSubmittedNewThreadDraft$,
      {
        request,
        draft,
        realtime: features[FeatureSwitchKey.RealtimeDrafts],
        submittedInput,
        submittedDocument,
        submittedAttachments,
      },
      signal,
    );
    if (createFirst) {
      set(draft.confirmThreadIdentity$, threadId);
    }
    const sent = customDirection
      ? Promise.resolve()
      : set(
          sendRawEvent$,
          {
            clearDraft: cleared,
            body: sendBody,
            direction,
            creation: createFirst
              ? undefined
              : { body: creation, confirm$: draft.confirmThreadIdentity$ },
          },
          signal,
        );
    const sendResult = Promise.all([
      sent,
      set(flushNewThreadDraft$, cleared, sent, signal),
    ]);
    return { threadId, sendResult };
  },
);

export const sendNewThread$ = command(
  async (
    { set },
    request: SendNewThreadMessageRequest,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const result = await set(sendNewThreadMessage$, request, signal);
    if (!result) {
      return false;
    }

    await Promise.all([
      result.sendResult,
      set(
        routeMainChatThread$,
        {
          threadId: result.threadId,
          ...(request.routeSearchParams
            ? { searchParams: request.routeSearchParams }
            : {}),
        },
        signal,
      ),
    ]);
    signal.throwIfAborted();
    return true;
  },
);

export const sendNewThreadWithoutNavigation$ = command(
  async (
    { set },
    request: SendNewThreadMessageRequest,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const result = await set(sendNewThreadMessage$, request, signal);
    if (!result) {
      return false;
    }
    await result.sendResult;
    signal.throwIfAborted();
    return true;
  },
);
