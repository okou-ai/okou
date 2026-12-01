import { suggestionFeedbacks } from "@okouai/api-contracts/contracts/suggestion-context";
import type { SuggestionPresetSelection } from "@okouai/api-contracts/contracts/chat-event-send";
import type { InitialRemoteAccessOverride } from "@okouai/api-contracts/contracts/chat-remote-access";
import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import type {
  GenerationTemplateRequest,
  ResolvedAttachFile,
  UserMessageDocument,
  UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import { phoneUseContract } from "@okouai/api-contracts/client/phone-use";
import type { PhoneUseSelection } from "@okouai/api-contracts/contracts/phone-use";
import type { PendingChatConnectorAccess } from "../okou-page/chat-connector-access.ts";
import type { AvailableRunModelsResponse } from "@okouai/api-contracts/contracts/model-providers";
import type { ModelSettings } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import type { UserModelPreferenceResponse } from "@okouai/api-contracts/contracts/user-model-preference";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { nowDate } from "../../lib/time.ts";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { modelCatalog$, type ModelCatalog } from "../external/model-catalog.ts";
import { availableRunModels$ } from "../external/run-models.ts";
import { userModelPreference$ } from "../external/user-model-preference.ts";
import { logger } from "../log.ts";
import { clearComposerDraft$ } from "../okou-page/workspace-draft.ts";
import {
  talkDraft$,
  type DraftSignals,
  type ChatAttachment,
  type PendingThreadIdentity,
} from "../okou-page/chat-draft.ts";
import { chatPageModelSelection$ } from "../okou-page/chat-page.ts";
import {
  rememberComposerTaskForThread$,
  type ComposerTaskSelection,
} from "../okou-page/composer-task-handoff.ts";
import {
  isServiceTierAvailableForSelection,
  resolveDefaultModelSelection,
} from "../okou-page/model-default-selection.ts";
import { selectedModelAvailable$ } from "../okou-page/model-first-personal-oauth.ts";
import { requestedNewThreadReasoningEffort } from "../okou-page/model-reasoning-effort.ts";
import {
  textToMessageDocument,
  type EditorDocumentSnapshot,
} from "../okou-page/user-message-document-codec.ts";
import { detachedNavigateTo$, searchParams$ } from "../route.ts";
import { sendChatEvent } from "./chat-event-api.ts";
import type { ChatForwardContext } from "./chat-forward.ts";
import { registerOptimisticChatThreadEvent$ } from "./chat-thread-event-sourcing.ts";
import { loadRightThread$ } from "./chat-thread-pane-navigation.ts";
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

export type NewChatThreadPane = "main" | "sidebar";

interface NewChatThreadTarget {
  readonly projectId?: string;
}

const SIDEBAR_PARAM = "sidebar";
const PWA_COMPOSE_PARAM = "compose";

const L = logger("NewChatThread");

export const newChatThreadDisabled$ = computed(() => {
  return false;
});

interface SendNewThreadMessageRequest {
  /** A prepared title skips automatic title generation. */
  title?: string;
  /** The Project the new thread starts in. */
  projectId?: string;
  draft?: DraftSignals;
  suggestionPreset?: {
    readonly selection: SuggestionPresetSelection;
    readonly onUnavailable: () => Promise<void>;
    readonly onRejected: () => void;
    readonly onPrepared: (prepared: PreparedNewThreadMessage) => void;
    readonly prepared?: PreparedNewThreadMessage;
  };
  /** Send from an isolated draft without clearing the Agent's saved composer. */
  preserveWorkspaceDraft?: boolean;
  prompt: string;
  /** Undefined uses the composer selection; null resolves the member default. */
  modelSelection?: ModelProviderSelection | null;
  generationTemplate: GenerationTemplateRequest | undefined;
  generationTemplateTitleSnapshot?: string;
  editorDocument?: EditorDocumentSnapshot;
  computerUseHostId?: string | null;
  cloudBrowserEnabled?: boolean;
  /** What the composer was set to make, for the thread this send creates. */
  composerTask?: ComposerTaskSelection;
  routeSearchParams?: URLSearchParams;
  forward?: ChatForwardContext;
  /** Runs once the new thread is published, before its send is confirmed. */
  onOptimisticSend?: (threadId: string) => void;
  initialConnectorAccess?: PendingChatConnectorAccess;
  initialRemoteAccessOverrides?: readonly InitialRemoteAccessOverride[];
  initialPhoneUse?: PhoneUseSelection;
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
        selectedTemplate: generationTemplate,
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
  if (!userMessage) {
    throw new Error("Failed to serialize user message");
  }
  return userMessage;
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
  computerUseHostId,
  cloudBrowserEnabled,
  sourceRunId,
}: {
  threadId: string;
  clientEventId: string;
  prepared: PreparedNewThreadPayload;
  modelSelection: ModelProviderSelection;
  realAgentInPreviewEnabled: boolean;
  userMessage: UserMessageDocument;
  computerUseHostId?: string | null;
  cloudBrowserEnabled?: boolean;
  sourceRunId?: string;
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
    ...(computerUseHostId === undefined ? {} : { computerUseHostId }),
    ...(cloudBrowserEnabled === undefined ? {} : { cloudBrowserEnabled }),
    ...(sourceRunId === undefined ? {} : { sourceRunId }),
  };
}

function resolveNewThreadModelSelection(
  modelSelection: ModelProviderSelection | null,
  args: {
    readonly models: AvailableRunModelsResponse | null | undefined;
    readonly userPreference: UserModelPreferenceResponse | null | undefined;
    readonly catalog: ModelCatalog;
  },
): ModelProviderSelection | null {
  if (modelSelection) {
    return modelSelection.codexServiceTier !== undefined &&
      !isServiceTierAvailableForSelection({
        models: args.models,
        selectedModel: modelSelection.selectedModel,
        tier:
          modelSelection.codexServiceTier === "fast"
            ? "priority"
            : modelSelection.codexServiceTier,
      })
      ? { ...modelSelection, codexServiceTier: undefined }
      : modelSelection;
  }
  return resolveDefaultModelSelection({
    userPreference: args.userPreference,
    models: args.models,
    catalog: args.catalog,
  });
}

const resolveNewThreadModelSelection$ = command(
  async (
    { get, set },
    override: ModelProviderSelection | null | undefined,
    signal: AbortSignal,
  ) => {
    const [modelSelection, models, userPreference, catalog] = await Promise.all(
      [
        override === undefined ? get(chatPageModelSelection$) : override,
        get(availableRunModels$),
        get(userModelPreference$),
        get(modelCatalog$),
      ],
    );
    signal.throwIfAborted();
    const resolved = resolveNewThreadModelSelection(modelSelection, {
      models,
      userPreference,
      catalog,
    });
    if (
      resolved &&
      (await set(selectedModelAvailable$, resolved.selectedModel, signal))
    ) {
      return { modelSelection: resolved, models, catalog };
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
  ) => {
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

const routeSidebarChatThread$ = command(
  ({ get, set }, threadId: string): void => {
    if (!get(currentChatThreadId$)) {
      return;
    }
    set(loadRightThread$, threadId);
  },
);

const routeChatThread$ = command(
  async (
    { set },
    {
      pane,
      threadId,
      searchParams,
    }: {
      readonly pane: NewChatThreadPane;
      readonly threadId: string;
      readonly searchParams?: URLSearchParams;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();

    if (pane === "main") {
      set(routeMainChatThread$, {
        threadId,
        ...(searchParams ? { searchParams } : {}),
      });
    } else {
      await set(routeSidebarChatThread$, threadId);
    }
  },
);

const mintOptimisticThreadWithEvent$ = command(
  (
    { set },
    args: {
      readonly threadId: string;
      readonly eventId: string;
      readonly projectId?: string;
      readonly title?: string;
      readonly selectedModel: string | null;
      readonly serviceTier: "priority" | "ultrafast" | null;
      readonly modelSettings: ModelSettings;
      readonly computerUseHostId: string | null;
      readonly cloudBrowserEnabled: boolean;
    },
    signal: AbortSignal,
  ): void => {
    signal.throwIfAborted();
    L.debug("optimistic thread minted", {
      threadId: args.threadId,
    });
    set(registerOptimisticChatThreadEvent$, {
      id: args.eventId,
      kind: "created",
      chatThreadId: args.threadId,
      projectId: args.projectId,
      title: args.title ?? null,
      selectedModel: args.selectedModel,
      modelSettings: args.modelSettings,
      serviceTier: args.serviceTier,
      computerUseHostId: args.computerUseHostId,
      cloudBrowserEnabled: args.cloudBrowserEnabled,
    });
  },
);

async function createChatThread(
  args: {
    readonly createClient: ApiClientFactory;
    readonly projectId?: string;
    readonly title: string | undefined;
    readonly clientThreadId: string;
    readonly eventId: string;
    readonly modelSelection: ModelProviderSelection;
    readonly models: AvailableRunModelsResponse;
    readonly catalog: ModelCatalog;
    readonly codexExecution: boolean;
    readonly initialConnectorAccess?: PendingChatConnectorAccess;
    readonly initialRemoteAccessOverrides?: readonly InitialRemoteAccessOverride[];
    readonly initialPhoneUse?: PhoneUseSelection;
  },
  signal: AbortSignal,
): Promise<void> {
  const { selectedModel } = args.modelSelection;
  const selectedEffort = requestedNewThreadReasoningEffort(
    args.modelSelection,
    args.models.models.find((entry) => {
      return entry.model === selectedModel;
    }),
    args.catalog,
    args.codexExecution,
  );
  const client = args.createClient(chatThreadsContract);
  await accept(
    client.create({
      body: {
        projectId: args.projectId,
        clientThreadId: args.clientThreadId,
        eventId: args.eventId,
        model: selectedModel,
        serviceTier: apiServiceTierFromSelection(args.modelSelection),
        ...(selectedEffort === undefined
          ? {}
          : { reasoningEffort: selectedEffort }),
        ...(args.title ? { title: args.title } : {}),
        ...(args.initialRemoteAccessOverrides?.length
          ? {
              initialRemoteAccessOverrides: [
                ...args.initialRemoteAccessOverrides,
              ],
            }
          : {}),
      },
      fetchOptions: { signal },
    }),
    [201],
    signal,
  );
  signal.throwIfAborted();
  // The Chat must exist before its scoped preferences can be saved, and all
  // preferences must be accepted before its first event starts a Run.
  if (args.initialPhoneUse) {
    await accept(
      args.createClient(phoneUseContract).grant({
        body: {
          ...args.initialPhoneUse,
          threadId: args.clientThreadId,
          allow: true,
        },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
  }
  if (args.initialConnectorAccess) {
    const accessClient = args.createClient(chatConnectorAccessContract);
    for (const override of args.initialConnectorAccess.overrides) {
      await accept(
        accessClient.setThreadOverride({
          params: {
            threadId: args.clientThreadId,
            connectionId: override.connectionId,
          },
          body: { target: override.target, enabled: override.enabled },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
    }
    for (const selection of args.initialConnectorAccess.selections) {
      await accept(
        accessClient.setThreadCurrent({
          params: { threadId: args.clientThreadId },
          body: selection,
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
    }
  }
}

const startNewChatThreadCreate$ = command(
  async (
    { get, set },
    target: NewChatThreadTarget,
    signal: AbortSignal,
  ): Promise<{
    readonly threadId: string;
    readonly createResult: Promise<void>;
  }> => {
    const { projectId } = target;
    const threadId = crypto.randomUUID();
    const eventId = crypto.randomUUID();
    const models = await get(availableRunModels$);
    signal.throwIfAborted();
    const userPreference = await get(userModelPreference$);
    signal.throwIfAborted();
    const catalog = await get(modelCatalog$);
    signal.throwIfAborted();
    const modelSelection = resolveNewThreadModelSelection(null, {
      models,
      userPreference,
      catalog,
    });
    if (!modelSelection) {
      throw new Error("A model selection is required");
    }
    signal.throwIfAborted();
    await set(
      mintOptimisticThreadWithEvent$,
      {
        threadId,
        eventId,
        projectId,
        selectedModel: modelSelection.selectedModel,
        modelSettings: modelSelection.modelSettings ?? {},
        serviceTier: apiServiceTierFromSelection(modelSelection),
        computerUseHostId: null,
        cloudBrowserEnabled: false,
      },
      signal,
    );

    const createClient = get(apiClient$);
    L.debug("startNewChatThreadCreate$ POST chat-threads start", { threadId });
    const createResult = (async (): Promise<void> => {
      await createChatThread(
        {
          createClient,
          projectId,
          title: undefined,
          clientThreadId: threadId,
          eventId,
          modelSelection,
          models,
          catalog,
          codexExecution: (await get(featureSwitches$))[
            FeatureSwitchKey.CodexExecution
          ],
        },
        signal,
      );
      L.debug("startNewChatThreadCreate$ POST chat-threads 201", { threadId });
      signal.throwIfAborted();
    })();

    return { threadId, createResult };
  },
);

export const createNewChatThread$ = command(
  async (
    { get, set },
    target: NewChatThreadTarget,
    pane: NewChatThreadPane,
    signal: AbortSignal,
  ) => {
    const targetPane =
      pane === "sidebar" && get(currentChatThreadId$) ? "sidebar" : "main";
    const result = await set(startNewChatThreadCreate$, target, signal);

    await set(
      routeChatThread$,
      { pane: targetPane, threadId: result.threadId },
      signal,
    );
    await result.createResult;
  },
);

/** The thread row, created alongside the send it is about to carry. */
async function createNewThreadRecord(
  args: Parameters<typeof createChatThread>[0],
  signal: AbortSignal,
): Promise<void> {
  await createChatThread(args, signal);
  L.debug("sendNewThreadMessage$ POST chat-threads 201", {
    threadId: args.clientThreadId,
  });
  signal.throwIfAborted();
}

const mintNewThreadSubmission$ = command(
  async (
    { set },
    request: Pick<
      SendNewThreadMessageRequest,
      "projectId" | "title" | "computerUseHostId" | "cloudBrowserEnabled"
    >,
    identity: Omit<PendingThreadIdentity, "intent">,
    submission: {
      readonly modelSelection: ModelProviderSelection;
      readonly userMessage: UserMessageDocument;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const { modelSelection, userMessage } = submission;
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
    await set(
      mintOptimisticThreadWithEvent$,
      {
        threadId: identity.threadId,
        eventId: identity.chatThreadEventId,
        projectId: request.projectId,
        title: request.title,
        selectedModel: modelSelection.selectedModel,
        modelSettings: modelSelection.modelSettings ?? {},
        serviceTier: apiServiceTierFromSelection(modelSelection),
        computerUseHostId: request.computerUseHostId ?? null,
        cloudBrowserEnabled: request.cloudBrowserEnabled ?? false,
      },
      signal,
    );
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
    const { suggestionPreset } = request;
    const customDirection =
      !suggestionPreset && suggestionFeedbacks(userMessage).length > 0;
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
          JSON.stringify(
            suggestionPreset?.selection ?? {
              projectId: request.projectId,
              title: request.title,
              userMessage,
              modelSelection,
              computerUseHostId: request.computerUseHostId,
              cloudBrowserEnabled: request.cloudBrowserEnabled,
              initialConnectorAccess: request.initialConnectorAccess,
              initialRemoteAccessOverrides:
                request.initialRemoteAccessOverrides,
              initialPhoneUse: request.initialPhoneUse,
            },
          ),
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
      readonly submittedInput: string;
      readonly submittedDocument: EditorDocumentSnapshot | null;
      readonly submittedAttachments: readonly ChatAttachment[];
      readonly submittedTemplate: GenerationTemplateRequest | undefined;
    },
    signal: AbortSignal,
  ) => {
    const { draft, request } = args;
    const unchanged =
      get(draft.input$) === args.submittedInput &&
      set(draft.readEditorDocument$) === args.submittedDocument &&
      get(draft.attachments$) === args.submittedAttachments &&
      get(draft.generationTemplate$) === args.submittedTemplate;
    if (!unchanged) {
      return;
    }
    set(draft.clear$);
    if (!request.forward && !request.preserveWorkspaceDraft) {
      await set(clearComposerDraft$, signal);
    }
  },
);

function newThreadRecordOptions(args: {
  readonly createClient: ApiClientFactory;
  readonly request: SendNewThreadMessageRequest;
  readonly identity: {
    readonly threadId: string;
    readonly chatThreadEventId: string;
  };
  readonly resolved: {
    readonly modelSelection: ModelProviderSelection;
    readonly models: AvailableRunModelsResponse;
    readonly catalog: ModelCatalog;
  };
  readonly codexExecution: boolean;
}): Parameters<typeof createChatThread>[0] {
  const { createClient, request, identity, resolved, codexExecution } = args;
  return {
    createClient,
    projectId: request.projectId,
    title: request.title,
    clientThreadId: identity.threadId,
    eventId: identity.chatThreadEventId,
    modelSelection: resolved.modelSelection,
    models: resolved.models,
    catalog: resolved.catalog,
    codexExecution,
    initialConnectorAccess: request.initialConnectorAccess,
    initialRemoteAccessOverrides: request.initialRemoteAccessOverrides,
    initialPhoneUse: request.initialPhoneUse,
  };
}

function requiresThreadBeforeSend(
  request: SendNewThreadMessageRequest,
  customDirection: boolean,
): boolean {
  return Boolean(
    request.initialConnectorAccess ||
    request.initialPhoneUse ||
    customDirection,
  );
}

const prepareNewThreadMessage$ = command(
  async (
    { get, set },
    request: SendNewThreadMessageRequest,
    signal: AbortSignal,
  ) => {
    const draft = request.draft ?? get(talkDraft$);
    const direction = get(draft.suggestionDirection$);
    const draftSnapshot = {
      draft,
      submittedInput: get(draft.input$),
      submittedDocument: set(draft.readEditorDocument$),
      submittedAttachments: get(draft.attachments$),
      submittedTemplate: get(draft.generationTemplate$),
    };
    const resolved = await set(
      resolveNewThreadModelSelection$,
      request.modelSelection,
      signal,
    );
    if (!resolved) {
      return null;
    }
    const prepared = await set(
      prepareUserMessageFromDraft$,
      draft,
      request.prompt,
      signal,
    );
    if (!prepared) {
      return null;
    }
    const features = await get(featureSwitches$);
    signal.throwIfAborted();
    const { modelSelection } = resolved;
    const userMessage = withSelectedModelAnnotation(
      userMessageForNewThread(request, prepared),
      modelSelection.selectedModel,
      apiServiceTierFromSelection(modelSelection) ?? undefined,
    );
    const identity = await set(
      reserveNewThreadSubmissionIdentity$,
      { request, draft, userMessage, modelSelection },
      signal,
    );
    const creation = newThreadRecordOptions({
      createClient: get(apiClient$),
      request,
      identity,
      resolved,
      codexExecution: features[FeatureSwitchKey.CodexExecution],
    });
    const sendBody = newThreadSendBody({
      threadId: identity.threadId,
      clientEventId: identity.clientEventId,
      prepared,
      modelSelection,
      realAgentInPreviewEnabled:
        features[FeatureSwitchKey.RealAgentInPreview] ?? false,
      userMessage,
      computerUseHostId: request.computerUseHostId,
      cloudBrowserEnabled: request.cloudBrowserEnabled,
      sourceRunId: request.forward?.runId,
    });
    return {
      identity,
      draftSnapshot,
      direction,
      modelSelection,
      userMessage,
      creation,
      sendBody,
    };
  },
);

export type PreparedNewThreadMessage = NonNullable<
  Awaited<ReturnType<(typeof prepareNewThreadMessage$)["write"]>>
>;

const sendNewThreadMessage$ = command(
  async (
    { set },
    request: SendNewThreadMessageRequest,
    signal: AbortSignal,
  ): Promise<{
    readonly threadId: string;
    readonly sendResult: Promise<void>;
  } | null> => {
    // A receipt replay uses the prepared message even if model or file state changed.
    const captured =
      request.suggestionPreset?.prepared ??
      (await set(prepareNewThreadMessage$, request, signal));
    signal.throwIfAborted();
    if (!captured) {
      return null;
    }
    const {
      identity,
      draftSnapshot,
      direction,
      modelSelection,
      userMessage,
      creation,
      sendBody,
    } = captured;
    const { threadId, clientEventId, chatThreadEventId, customDirection } =
      identity;
    const { createClient } = creation;
    const { draft } = draftSnapshot;
    const { suggestionPreset } = request;
    L.debug("sendNewThreadMessage$ POST chat-threads start", { threadId });
    const createResult =
      !suggestionPreset && requiresThreadBeforeSend(request, customDirection)
        ? createNewThreadRecord(creation, signal)
        : null;
    // Accept explicit Chat access before publishing an optimistic chat or clearing its composer.
    if (createResult) {
      await createResult;
      signal.throwIfAborted();
    }
    if (suggestionPreset) {
      const selectedEffort = requestedNewThreadReasoningEffort(
        modelSelection,
        creation.models.models.find((entry) => {
          return entry.model === modelSelection.selectedModel;
        }),
        creation.catalog,
        creation.codexExecution,
      );
      const body = {
        ...sendBody,
        threadId: undefined,
        clientThreadId: threadId,
        chatThreadEventId,
        suggestionPreset: suggestionPreset.selection,
        model: modelSelection.selectedModel,
        ...(selectedEffort === undefined
          ? {}
          : {
              runOptions: {
                ...sendBody.runOptions,
                reasoningEffort: selectedEffort,
              },
            }),
      };
      suggestionPreset.onPrepared(captured);
      const result = await sendChatEvent(createClient, body, signal, direction);
      signal.throwIfAborted();
      if (result.status !== 201) {
        set(draft.releaseThreadIdentity$, threadId);
        if (
          result.status === 409 &&
          result.body.error.code === "SUGGESTION_PRESET_UNAVAILABLE"
        ) {
          await suggestionPreset.onUnavailable();
          signal.throwIfAborted();
          return null;
        }
        suggestionPreset.onRejected();
        return await accept(Promise.resolve(result), [201], signal);
      }
    } else if (customDirection) {
      // A failed or unknown delivery can replay the same custom quote and IDs.
      await sendChatEvent(createClient, sendBody, signal, direction);
      signal.throwIfAborted();
    }
    await set(
      mintNewThreadSubmission$,
      request,
      { threadId, clientEventId, chatThreadEventId },
      {
        modelSelection,
        userMessage,
      },
      signal,
    );
    if (request.composerTask) {
      set(rememberComposerTaskForThread$, threadId, request.composerTask);
    }
    request.onOptimisticSend?.(threadId);
    const clearDraftResult = set(
      clearSubmittedNewThreadDraft$,
      { request, ...draftSnapshot },
      signal,
    );
    const sendResult = (async (): Promise<void> => {
      await Promise.all([
        clearDraftResult,
        suggestionPreset
          ? undefined
          : (createResult ?? createNewThreadRecord(creation, signal)),
      ]);
      signal.throwIfAborted();
      set(draft.releaseThreadIdentity$, threadId);
      if (!customDirection && !suggestionPreset) {
        await sendChatEvent(createClient, sendBody, signal, direction);
      }
      signal.throwIfAborted();
      L.debug("sendNewThreadMessage$ POST chat/events 201", { threadId });
    })();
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

    await set(
      routeChatThread$,
      {
        pane: "main",
        threadId: result.threadId,
        ...(request.routeSearchParams
          ? { searchParams: request.routeSearchParams }
          : {}),
      },
      signal,
    );
    await result.sendResult;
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
