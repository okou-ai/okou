import { detachedNavigateTo$, searchParams$ } from "../route.ts";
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
import { createNewThreadRecord, sendRawEvent$ } from "./send-raw-event.ts";
import { sendChatEvent } from "./chat-event-api.ts";
import { withFirstSubmission } from "./chat-thread-submission.ts";
import type { ChatForwardContext } from "./chat-forward.ts";
import {
  hasNewThreadTarget$,
  registerOptimisticChatThreadEvent$,
} from "./chat-thread-event-sourcing.ts";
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

const PWA_COMPOSE_PARAM = "compose";

const L = logger("NewChatThread");

interface SendNewThreadMessageRequest {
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
    // The mobile compose parameter applies only on the start page.
    next.delete(PWA_COMPOSE_PARAM);
    set(detachedNavigateTo$, "/chats/:threadId", {
      pathParams: { threadId: args.threadId },
      searchParams: next,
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

const registerNewThread$ = command(
  (
    { get, set },
    creation: ReturnType<typeof newThreadBody>,
    modelSettings: ModelProviderSelection["modelSettings"],
    ensureThreadCreated$: DraftSignals["ensureThreadCreated$"] | undefined,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const event = {
      id: creation.eventId,
      kind: "created" as const,
      chatThreadId: creation.clientThreadId,
      projectId: creation.projectId,
      title: creation.title ?? null,
      selectedModel: creation.model,
      modelSettings: modelSettings ?? {},
      serviceTier: creation.serviceTier,
      workspace: creation.workspace ?? null,
    };
    if (!ensureThreadCreated$) {
      set(registerOptimisticChatThreadEvent$, event);
      return;
    }
    return set(
      ensureThreadCreated$,
      event,
      () => {
        return createNewThreadRecord(get(apiClient$), creation, signal);
      },
      signal,
    );
  },
);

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

const prepareNewThread$ = command(
  async (
    { get, set },
    request: SendNewThreadMessageRequest,
    signal: AbortSignal,
  ) => {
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
    const { modelSelection, models } = resolved;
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
      modelSelection.selectedModel,
      apiServiceTierFromSelection(modelSelection) ?? undefined,
    );
    const { threadId, clientEventId, chatThreadEventId, customDirection } =
      await set(
        reserveNewThreadSubmissionIdentity$,
        { request, draft, userMessage: annotatedUserMessage, modelSelection },
        signal,
      );
    L.debug("sendNewThreadMessage$ POST chat-threads start", { threadId });
    const creation = newThreadBody(
      request,
      { threadId, chatThreadEventId },
      modelSelection,
      models,
    );

    return {
      creation,
      modelSettings: modelSelection.modelSettings,
      body: newThreadSendBody({
        threadId,
        clientEventId,
        prepared,
        modelSelection,
        realAgentInPreviewEnabled:
          features[FeatureSwitchKey.RealAgentInPreview] ?? false,
        userMessage: annotatedUserMessage,
        forward: request.forward,
      }),
      direction,
      customDirection,
      composer: {
        request,
        draft,
        realtime: features[FeatureSwitchKey.RealtimeDrafts],
        submittedInput,
        submittedDocument,
        submittedAttachments,
      },
    };
  },
);

type PreparedNewThread = NonNullable<
  Awaited<ReturnType<typeof prepareNewThread$.write>>
>;

const submitNewThread$ = withFirstSubmission(
  command(
    async (
      { get, set },
      input: PreparedNewThread & { navigate: boolean },
      signal: AbortSignal,
    ) => {
      const {
        body,
        creation,
        modelSettings,
        direction,
        customDirection,
        composer,
      } = input;
      const { threadId, clientEventId, userMessage } = body;
      const { draft, request, realtime } = composer;
      // Workspaces and custom follow-ups require a saved chat before sending.
      const creationRequest = set(
        registerNewThread$,
        creation,
        modelSettings,
        request.workspace || customDirection
          ? draft.ensureThreadCreated$
          : undefined,
        signal,
      );
      if (creationRequest) {
        await creationRequest;
        signal.throwIfAborted();
        set(draft.confirmThreadIdentity$, threadId);
        if (!set(hasNewThreadTarget$, threadId)) {
          // Keep the original workspace or suggestion draft for the user.
          toast.error(
            i18n.t(($) => {
              return $.chat.thread.notFound;
            }),
          );
          return false;
        }
      }
      // Keep the custom composer and card until the server accepts the input.
      if (customDirection) {
        await sendChatEvent(get(apiClient$), body, signal, direction);
        signal.throwIfAborted();
      }
      set(appendOptimisticChatEvent$, {
        awaitingCreation: !creationRequest && !!realtime,
        ...createOptimisticChatEventEntry(
          createNewThreadOptimisticEventEntry({
            threadId,
            clientEventId,
            userMessage,
          }),
        ),
      });
      L.debug("optimistic thread minted", { threadId });
      request.onOptimisticSend?.(threadId);
      const cleared = set(clearSubmittedNewThreadDraft$, composer, signal);
      const sent = customDirection
        ? Promise.resolve()
        : set(
            sendRawEvent$,
            {
              clearDraft: cleared,
              firstInput: true,
              body,
              direction,
              creation: creationRequest
                ? undefined
                : { body: creation, confirm$: draft.confirmThreadIdentity$ },
            },
            signal,
          );
      if (input.navigate) {
        set(
          routeMainChatThread$,
          { threadId, searchParams: request.routeSearchParams },
          signal,
        );
      }
      // Clearing a saved draft can fail before creation responds. Keep the
      // chat busy until the send has recorded whether creation needs a retry.
      const results = await Promise.allSettled([
        sent,
        set(flushNewThreadDraft$, cleared, sent, signal),
      ]);
      signal.throwIfAborted();
      for (const result of results) {
        if (result.status === "rejected") {
          throw result.reason;
        }
      }
      return true;
    },
  ),
);

function createSendNewThread(navigate: boolean) {
  return command(
    async (
      { set },
      request: SendNewThreadMessageRequest,
      signal: AbortSignal,
    ) => {
      const prepared = await set(prepareNewThread$, request, signal);
      return prepared
        ? set(submitNewThread$, { ...prepared, navigate }, signal)
        : false;
    },
  );
}

export const sendNewThread$ = createSendNewThread(true);
export const sendNewThreadWithoutNavigation$ = createSendNewThread(false);
