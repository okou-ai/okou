import { chatThreadDraftSchema } from "@okouai/api-contracts/validators/chat-threads";
import { command, computed, state, type Command } from "ccstate";
import { chatArtifactCatalogChangedEvent } from "@okouai/api-contracts/validators/artifact-catalog";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import {
  chatThreadByIdContract,
  chatThreadDraftContract,
  chatThreadModelSelectionContract,
} from "@okouai/api-contracts/client/chat-threads";
import { composerDraftContract } from "@okouai/api-contracts/client/composer-draft";
import type { ChatThreadDraftRequest } from "@okouai/api-contracts/contracts/chat-threads";
import type { DraftSignals } from "../okou-page/chat-draft.ts";
import { buildDraftPersistencePayload } from "../okou-page/draft-persistence.ts";
import { debounceCommand, resetSignal } from "../utils.ts";
import { collectSuccessfulAttachmentInfos } from "./resolve-draft-attachments.ts";
import type { ModelSettingsPatch } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { accept } from "../../lib/accept.ts";
import { nowDate } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import {
  apiServiceTierFromSelection,
  threadCodexServiceTierFromSelection,
} from "./model-selection-request.ts";
import {
  setAblyInvalidationLoop$,
  setAblyLoop$,
  type RealtimeInvalidationCommands,
} from "../realtime.ts";
import { logger } from "../log.ts";
import {
  reloadSidebarDraftThreads$,
  sidebarDraftThreadIds$,
} from "./sidebar-draft-threads.ts";
import {
  chatThreadMetaMap$,
  optimisticChatThreadCreateUnsettled,
  registerOptimisticChatThreadEvent$,
  type ThreadMeta,
} from "./chat-thread-event-sourcing.ts";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";

interface ChatThreadRealtimeInvalidations {
  readonly automations: RealtimeInvalidationCommands;
  readonly usage: RealtimeInvalidationCommands;
}

interface ChatThreadRealtimeHandlers {
  readonly onArtifactCatalogChanged$: Command<
    Promise<boolean> | boolean,
    [AbortSignal]
  >;
  readonly onArtifactsChanged$: Command<
    Promise<boolean> | boolean,
    [AbortSignal]
  >;
  readonly onWorkflowsChanged$: Command<
    Promise<boolean> | boolean,
    [AbortSignal]
  >;
}

interface PatchModelSelectionArgs {
  readonly threadId: string;
  readonly modelSelection: ModelProviderSelection | null;
}

interface SubscribeRealtimeArgs {
  readonly threadId: string;
  readonly invalidations: ChatThreadRealtimeInvalidations;
  readonly handlers: ChatThreadRealtimeHandlers;
}

function changedModelSettingsPatch(args: {
  readonly threadMeta: ThreadMeta | undefined;
  readonly selection: ModelProviderSelection | null;
}): ModelSettingsPatch | undefined {
  const selection = args.selection;
  const selectedModel = selection?.selectedModel;
  if (
    !args.threadMeta ||
    !selection ||
    args.threadMeta.selectedModel !== selectedModel ||
    selectedModel === undefined ||
    selectedModel === null
  ) {
    return undefined;
  }
  const selectedEffort = selection.modelSettings?.[selectedModel]?.effort;
  if (
    selectedEffort === undefined ||
    args.threadMeta.modelSettings[selectedModel]?.effort === selectedEffort
  ) {
    return undefined;
  }
  return { model: selectedModel, effort: selectedEffort };
}

type ChatRealtimeSubscription =
  | {
      readonly kind: "invalidate";
      readonly scope?: "credential" | "user";
      readonly topic: string;
      readonly invalidations: RealtimeInvalidationCommands;
    }
  | {
      readonly kind: "command";
      readonly topic: string;
      readonly loopCommand$: Command<Promise<boolean> | boolean, [AbortSignal]>;
    };

export const patchChatThreadModelSelection$ = command(
  async (
    { get, set },
    { threadId, modelSelection }: PatchModelSelectionArgs,
    signal: AbortSignal,
  ) => {
    const threadMeta = get(chatThreadMetaMap$).get(threadId);
    const modelSettingsPatch = changedModelSettingsPatch({
      threadMeta,
      selection: modelSelection,
    });
    const reasoningEffort = modelSettingsPatch?.effort;
    const effortUpdate =
      reasoningEffort === undefined ? {} : { reasoningEffort };
    const modelSelectionEventId = crypto.randomUUID();
    const serviceTierEventId = crypto.randomUUID();
    if (threadMeta) {
      const createdAt = nowDate().toISOString();
      set(registerOptimisticChatThreadEvent$, {
        id: modelSelectionEventId,
        kind: "model_selection_updated",
        chatThreadId: threadId,
        selectedModel: modelSelection?.selectedModel ?? null,
        ...(modelSettingsPatch === undefined ? {} : { modelSettingsPatch }),
        createdAt,
      });
      set(registerOptimisticChatThreadEvent$, {
        id: serviceTierEventId,
        kind: "service_tier_updated",
        chatThreadId: threadId,
        serviceTier: apiServiceTierFromSelection(modelSelection),
        createdAt,
      });
    }

    const client = get(apiClient$)(chatThreadModelSelectionContract);
    await accept(
      client.update({
        params: { id: threadId },
        body: {
          model: modelSelection?.selectedModel ?? null,
          ...effortUpdate,
          codexServiceTier: threadCodexServiceTierFromSelection(modelSelection),
          eventId: modelSelectionEventId,
          serviceTierEventId,
        },
        fetchOptions: { signal },
      }),
      [204],
    );
  },
);

const L = logger("ChatThreadRealtime");

export const subscribeChatThreadRealtime$ = command(
  (
    { set },
    { threadId, invalidations, handlers }: SubscribeRealtimeArgs,
    signal: AbortSignal,
  ): void => {
    const subscriptions: ChatRealtimeSubscription[] = [
      {
        kind: "command",
        topic: chatArtifactCatalogChangedEvent(threadId),
        loopCommand$: handlers.onArtifactCatalogChanged$,
      },
      {
        kind: "command",
        topic: artifactChangedTopic,
        loopCommand$: handlers.onArtifactsChanged$,
      },
      {
        kind: "invalidate",
        topic: `chatThreadAutomationsChanged:${threadId}`,
        invalidations: invalidations.automations,
      },
      {
        kind: "invalidate",
        scope: "credential",
        topic: `chatThreadUsageChanged:${threadId}`,
        invalidations: invalidations.usage,
      },
      {
        kind: "command",
        topic: `chatThreadWorkflowsChanged:${threadId}`,
        loopCommand$: handlers.onWorkflowsChanged$,
      },
    ];

    const options = {
      onError: (error: unknown) => {
        L.warn("chat thread realtime subscriptions failed", error);
      },
    };
    for (const subscription of subscriptions) {
      if (subscription.kind === "invalidate") {
        set(
          setAblyInvalidationLoop$,
          {
            ...(subscription.scope === undefined
              ? {}
              : { scope: subscription.scope }),
            topic: subscription.topic,
            invalidations: subscription.invalidations,
            options,
          },
          signal,
        );
        continue;
      }
      set(
        setAblyLoop$,
        {
          topic: subscription.topic,
          loopCommand$: subscription.loopCommand$,
          options,
        },
        signal,
      );
    }
  },
);

export function createRemoteChatThreadDraft(threadId: string) {
  const optimisticCreateUnsettled$ =
    optimisticChatThreadCreateUnsettled(threadId);
  return computed(async (get) => {
    if (get(optimisticCreateUnsettled$)) {
      return null;
    }
    const result = await accept(
      get(apiClient$)(chatThreadDraftContract).get({
        params: { id: threadId },
      }),
      [200],
    );
    return chatThreadDraftSchema.parse(result.body);
  });
}

// A debounced or failed save still belongs to this window after switching
// threads. A later successful write for that draft releases the hold.
const pendingDesktopDrafts$ = state(new Set<string | null>());
export const hasUnsavedDesktopDraft$ = computed((get) => {
  return get(pendingDesktopDrafts$).size > 0;
});
const markDraft$ = command(({ set }, id: string | null, pending: boolean) => {
  if (window.okouDesktop) {
    set(pendingDesktopDrafts$, (current) => {
      if (current.has(id) === pending) {
        return current;
      }
      const next = new Set(current);
      if (pending) {
        next.add(id);
      } else {
        next.delete(id);
      }
      return next;
    });
  }
});

/** Each workspace or thread draft owns its own debounce and cancellation state. */
export function createDraftSync(draft: DraftSignals, threadId: string | null) {
  const reset$ = resetSignal();
  const creating$ =
    threadId === null ? null : optimisticChatThreadCreateUnsettled(threadId);
  const write$ = command(
    async ({ get, set }, action: "save" | "clear", signal: AbortSignal) => {
      if (creating$ && get(creating$)) {
        return;
      }

      let body: ChatThreadDraftRequest;
      if (action === "clear") {
        body = { draftUserMessage: null, draftAttachments: null };
      } else {
        signal.throwIfAborted();
        const files = get(draft.attachments$);
        const uploads = files.map((file) => {
          return get(file.fileInfo$);
        });
        const infos = await Promise.allSettled(uploads);
        signal.throwIfAborted();
        // A failed lookup must not overwrite the saved draft with a subset.
        for (const info of infos) {
          if (info.status === "rejected") {
            throw info.reason;
          }
        }
        const attachments = collectSuccessfulAttachmentInfos(files, infos).map(
          ({ attachment, info }) => {
            const annotations = get(attachment.annotations$);
            const annotatedFileId = get(attachment.annotatedFileId$);
            return {
              ...info,
              filename: attachment.filename,
              ...(annotatedFileId ? { annotatedFileId } : {}),
              ...(annotations ? { annotations } : {}),
            };
          },
        );
        const payload = buildDraftPersistencePayload({
          input: get(draft.input$),
          editorDocument: set(draft.readEditorDocument$),
          restoredUserMessage: set(draft.peekRestoredUserMessage$),
          generationTemplate: get(draft.generationTemplate$),
          attachments,
          voiceClipIds: get(draft.voiceClipIds$),
        });
        body = {
          draftUserMessage: payload.userMessage,
          draftAttachments: payload.attachments,
        };
      }

      const fetchOptions = { signal };
      if (threadId === null) {
        const client = get(apiClient$)(composerDraftContract);
        await accept(client.patch({ body, fetchOptions }), [204], signal);
        signal.throwIfAborted();
        set(markDraft$, threadId, false);
        return;
      }
      const direction =
        body.draftUserMessage && get(draft.suggestionDirection$);
      if (direction?.direction_type === "preset") {
        body.suggestionPreset = direction;
      }
      const client = get(apiClient$)(chatThreadByIdContract);
      const params = { id: threadId };
      await accept(
        client.patch({ params, body, fetchOptions }),
        [200, 204],
        signal,
      );
      signal.throwIfAborted();
      set(markDraft$, threadId, false);
      // Editing an already listed draft does not change the sidebar indicator.
      const listed = await get(sidebarDraftThreadIds$);
      signal.throwIfAborted();
      if (listed.has(threadId) !== (body.draftUserMessage !== null)) {
        set(reloadSidebarDraftThreads$);
      }
    },
  );
  const debouncedWrite$ = debounceCommand(write$, 500);
  return {
    queueDraftSync$: command(({ set }, signal: AbortSignal) => {
      set(markDraft$, threadId, true);
      return set(debouncedWrite$, "save", set(reset$, signal));
    }),
    cancelDraftSync$: command(({ set }) => {
      set(reset$);
    }),
    flushDraftClear$: command(({ set }, signal: AbortSignal) => {
      set(reset$);
      set(markDraft$, threadId, true);
      return set(write$, "clear", signal);
    }),
  };
}
