import {
  chatThreadDraftSchema,
  draftSnapshotSchema,
  type DraftSnapshot,
} from "@okouai/api-contracts/validators/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import {
  createRestoredAttachment,
  type ChatAttachment,
  type DraftSignals,
} from "../okou-page/chat-draft.ts";
import { userMessageDraftState } from "../okou-page/user-message-document-codec.ts";
import { command, computed, state, type State, type Command } from "ccstate";
import { chatArtifactCatalogChangedEvent } from "@okouai/api-contracts/validators/artifact-catalog";
import {
  chatThreadByIdContract,
  chatThreadDraftContract,
  chatThreadModelSelectionContract,
} from "@okouai/api-contracts/client/chat-threads";
import { composerDraftContract } from "@okouai/api-contracts/client/composer-draft";
import type {
  ChatThreadDraft,
  ChatThreadDraftRequest,
} from "@okouai/api-contracts/contracts/chat-threads";
import { withQuotedMediaDocument } from "../../lib/media-quote.ts";
import { buildDraftPersistencePayload } from "../okou-page/draft-persistence.ts";
import { isAwaitingThreadCreation$ } from "./optimistic-chat-events.ts";
import { deferDraftUntilCreated$ } from "./chat-thread-creation.ts";
import {
  createDeferredPromise,
  debounceCommand,
  resetSignal,
  throttleCommand,
} from "../utils.ts";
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
  subscribeAblyPayload$,
  type RealtimeInvalidationCommands,
} from "../realtime.ts";
import {
  chatThreadMetaMap$,
  optimisticChatThreadCreateUnsettled,
  registerOptimisticChatThreadEvent$,
  type ThreadMeta,
} from "./chat-thread-event-sourcing.ts";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";

interface ChatThreadRealtimeInvalidations {
  readonly usage: RealtimeInvalidationCommands;
  readonly artifactCatalog: RealtimeInvalidationCommands;
}

interface ChatThreadRealtimeHandlers {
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
      readonly scope: "credential" | "member";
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

export const subscribeChatThreadRealtime$ = command(
  (
    { set },
    { threadId, invalidations, handlers }: SubscribeRealtimeArgs,
    signal: AbortSignal,
  ): void => {
    const subscriptions: ChatRealtimeSubscription[] = [
      {
        kind: "invalidate",
        scope: "member",
        topic: chatArtifactCatalogChangedEvent(threadId),
        invalidations: invalidations.artifactCatalog,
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

    for (const subscription of subscriptions) {
      if (subscription.kind === "invalidate") {
        set(
          setAblyInvalidationLoop$,
          {
            scope: subscription.scope,
            topic: subscription.topic,
            invalidations: subscription.invalidations,
          },
          signal,
        );
        continue;
      }
      set(
        setAblyLoop$,
        {
          scope: "member",
          topic: subscription.topic,
          loopCommand$: subscription.loopCommand$,
        },
        signal,
      );
    }
  },
);

// A receipt may refer to the editing branch. The canonical API snapshot
// can have the same revision but include another device's edits.
function alreadyApplied(previous: DraftSnapshot | null, next: DraftSnapshot) {
  return (
    previous &&
    (previous.revision > next.revision ||
      (previous.revision === next.revision && previous.ydoc === next.ydoc))
  );
}

interface PendingDraftWrite {
  readonly signal: AbortSignal;
  readonly readers: Set<() => void>;
}

interface DraftSyncState {
  readonly snapshot$: State<DraftSnapshot | null>;
  readonly pendingWrite$: State<PendingDraftWrite | null>;
  readonly dirty$: State<boolean>;
  readonly changes$: State<number>;
  readonly queuedRemote$: State<ChatThreadDraft | null>;
}

function addReusableAttachment(
  reusable: Map<string, ChatAttachment[]>,
  id: string,
  attachment: ChatAttachment,
) {
  const group = reusable.get(id);
  if (group) {
    group.push(attachment);
  } else {
    reusable.set(id, [attachment]);
  }
}

const resolveReusableAttachments$ = command(
  async ({ get }, draft: DraftSignals, signal: AbortSignal) => {
    const reusable = new Map<string, ChatAttachment[]>();
    const uploads: ChatAttachment[] = [];
    for (const existing of get(draft.attachments$)) {
      if (existing.restoredFileId) {
        addReusableAttachment(reusable, existing.restoredFileId, existing);
      } else {
        uploads.push(existing);
      }
    }
    if (uploads.length > 0) {
      const infos = await Promise.allSettled(
        uploads.map((existing) => {
          return get(existing.fileInfo$);
        }),
      );
      signal.throwIfAborted();
      for (const [index, existing] of uploads.entries()) {
        const info = infos[index];
        if (info?.status === "fulfilled" && info.value) {
          addReusableAttachment(reusable, info.value.id, existing);
        }
      }
    }
    return reusable;
  },
);

function createDraftReader(
  draft: DraftSignals,
  threadId: string | null,
  { snapshot$, dirty$, queuedRemote$ }: DraftSyncState,
) {
  const read$ = command(async ({ get }, signal: AbortSignal) => {
    const api = get(apiClient$);

    const result =
      threadId === null
        ? await accept(
            api(composerDraftContract).get({ fetchOptions: { signal } }),
            [200],
            signal,
          )
        : await accept(
            api(chatThreadDraftContract).get({
              params: { id: threadId },
              fetchOptions: { signal },
            }),
            [200],
            signal,
          );
    return chatThreadDraftSchema.parse(result.body);
  });
  const deferIfBusy$ = command(
    (
      { get, set },
      remote: ChatThreadDraft,
      sync: DraftSnapshot,
      previous: DraftSnapshot | null,
    ) => {
      if (!get(dirty$) && !get(draft.composerDraftHandoff$)) {
        return false;
      }
      const queued = get(queuedRemote$)?.sync;
      if (!queued || queued.revision < sync.revision) {
        set(queuedRemote$, remote);
      }
      if (!previous) {
        set(snapshot$, sync);
      }
      return true;
    },
  );
  const receive$ = command(
    async ({ get, set }, remote: ChatThreadDraft, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (!remote.sync) {
        return;
      }
      const previous = get(snapshot$);
      if (
        alreadyApplied(previous, remote.sync) ||
        set(deferIfBusy$, remote, remote.sync, previous)
      ) {
        return;
      }
      if (
        previous?.epoch === remote.sync.epoch &&
        previous.ydoc === remote.sync.ydoc
      ) {
        set(queuedRemote$, null);
        set(snapshot$, remote.sync);
        return;
      }
      const restored = userMessageDraftState(remote);
      const reusable =
        restored && restored.attachments.length > 0
          ? await set(resolveReusableAttachments$, draft, signal)
          : new Map<string, ChatAttachment[]>();
      const latest = get(snapshot$);
      if (
        alreadyApplied(latest, remote.sync) ||
        set(deferIfBusy$, remote, remote.sync, latest)
      ) {
        return;
      }
      set(queuedRemote$, null);
      set(snapshot$, remote.sync);
      if (
        latest?.epoch === remote.sync.epoch &&
        latest.ydoc === remote.sync.ydoc
      ) {
        return;
      }
      if (restored) {
        await set(
          draft.seed$,
          {
            content: restored.content,
            userMessage: restored.userMessage,
            attachments: restored.attachments.map((file) => {
              return (
                reusable.get(file.id)?.shift() ?? createRestoredAttachment(file)
              );
            }),
            suggestionDirection: remote.suggestionPreset
              ? { ...remote.suggestionPreset, direction_type: "preset" }
              : undefined,
          },
          signal,
        );
      } else if (
        latest ||
        get(draft.hasLocalInput$) ||
        get(draft.quotedMedia$).length
      ) {
        set(draft.clear$);
      }
    },
  );

  return { read$, receive$ };
}

const draftChangedSchema = draftSnapshotSchema.pick({
  epoch: true,
  revision: true,
  signature: true,
});

function createDraftOpen(
  threadId: string | null,
  { read$, receive$ }: ReturnType<typeof createDraftReader>,
  { snapshot$, pendingWrite$ }: DraftSyncState,
) {
  const refresh$ = command(
    async ({ get, set }, payload: unknown, signal: AbortSignal) => {
      const change = draftChangedSchema.safeParse(payload);
      if (change.success) {
        // Ably can beat the PUT response. Let the writer install its receipt
        // before comparing. A failed write still needs the server snapshot.
        const pending = get(pendingWrite$);
        if (pending && !pending.signal.aborted) {
          const ready = createDeferredPromise<void>(signal);
          const resume = () => {
            if (!ready.settled()) {
              ready.resolve();
            }
          };
          pending.readers.add(resume);
          await ready.promise.finally(() => {
            pending.readers.delete(resume);
          });
          signal.throwIfAborted();
        }
        const local = get(snapshot$);
        if (
          local &&
          local.epoch === change.data.epoch &&
          (local.revision > change.data.revision ||
            (local.revision === change.data.revision &&
              local.signature === change.data.signature))
        ) {
          return false;
        }
      }
      const remote = await set(read$, signal);
      signal.throwIfAborted();
      await set(receive$, remote, signal);
      return false;
    },
  );
  return command(async ({ set }, signal: AbortSignal) => {
    await set(
      subscribeAblyPayload$,
      {
        scope: "credential",
        topic: "draftChanged:" + (threadId ?? "new"),
        loopCommand$: refresh$,
      },
      signal,
    );
    signal.throwIfAborted();
    return set(read$, signal);
  });
}

function startDraftWhenCreated(
  threadId: string | null,
  start$: Command<Promise<void>, [AbortSignal]>,
  save$: Command<Promise<void>, [AbortSignal]>,
  dirty$: State<boolean>,
) {
  if (threadId === null) {
    return start$;
  }
  // The pane owns its subscription, but a deferred save belongs to the draft
  // until a live pane finishes opening it and persists any local edits.
  const deferred$ = state(false);
  const resume$ = command(async ({ get, set }, signal: AbortSignal) => {
    await set(start$, signal);
    signal.throwIfAborted();
    if (get(dirty$)) {
      await set(save$, signal);
      signal.throwIfAborted();
    }
    set(deferred$, false);
  });
  return command(async ({ get, set }, signal: AbortSignal) => {
    if (set(deferDraftUntilCreated$, threadId, resume$, signal)) {
      set(deferred$, true);
      return;
    }
    await set(get(deferred$) ? resume$ : start$, signal);
  });
}

function createLiveDraft(
  draft: DraftSignals,
  threadId: string | null,
  syncState: DraftSyncState,
) {
  const reader = createDraftReader(draft, threadId, syncState);
  const { read$, receive$ } = reader;
  const { snapshot$, queuedRemote$, dirty$, changes$ } = syncState;
  const subscription$ = resetSignal();
  const opening$ = state<{
    parent: AbortSignal;
    signal: AbortSignal;
    promise: Promise<ChatThreadDraft>;
  } | null>(null);
  const open$ = createDraftOpen(threadId, reader, syncState);
  function withRealtime(
    save$: Command<Promise<void>, [AbortSignal]>,
    load$: Command<Promise<void>, [ChatThreadDraft | undefined, AbortSignal]>,
  ) {
    const start$ = command(
      async ({ get, set }, signal: AbortSignal): Promise<void> => {
        const features = await get(featureSwitches$);
        signal.throwIfAborted();
        if (!features[FeatureSwitchKey.RealtimeDrafts]) {
          set(snapshot$, null);
          return set(load$, undefined, signal);
        }
        const active = get(opening$);
        if (
          active?.parent === signal &&
          !active.signal.aborted &&
          !get(draft.composerDraftHandoff$)
        ) {
          await active.promise;
          signal.throwIfAborted();
          return;
        }
        const owner = set(subscription$, signal);
        const promise = set(open$, owner);
        set(opening$, { parent: signal, signal: owner, promise });
        const current = await promise;
        signal.throwIfAborted();
        owner.throwIfAborted();
        if (get(draft.composerDraftHandoff$)) {
          set(snapshot$, current.sync ?? null);
          return set(load$, current, owner);
        }
        await set(receive$, current, owner);
      },
    );
    return startDraftWhenCreated(threadId, start$, save$, dirty$);
  }

  const publish$ = command(
    async (
      { get, set },
      body: ChatThreadDraftRequest,
      action: "clear" | "save",
      changes: number,
      signal: AbortSignal,
    ) => {
      const opening = get(opening$);
      if (threadId && set(isAwaitingThreadCreation$, threadId)) {
        // Keep edits dirty for the creation receipt, including after a retry.
        return;
      }
      const sync =
        get(snapshot$) ??
        (opening && !opening.signal.aborted
          ? await opening.promise
          : await set(read$, signal)
        ).sync;
      signal.throwIfAborted();
      if (!sync) {
        throw new Error("Realtime draft unavailable");
      }
      const direction =
        threadId && body.draftUserMessage && get(draft.suggestionDirection$);
      const request = {
        ...body,
        sync,
        sent: action === "clear",
        ...(direction && direction.direction_type === "preset"
          ? { suggestionPreset: direction }
          : {}),
      };
      const api = get(apiClient$);
      const result =
        threadId === null
          ? await accept(
              api(composerDraftContract).sync({
                body: request,
                fetchOptions: { signal },
              }),
              [200],
              signal,
            )
          : await accept(
              api(chatThreadDraftContract).sync({
                params: { id: threadId },
                body: request,
                fetchOptions: { signal },
              }),
              [200],
              signal,
            );
      signal.throwIfAborted();
      // A rejected write triggers a refresh. Only the GET supplies the
      // matching editor content, so the receipt alone cannot mark it applied.
      const stale =
        action === "clear"
          ? result.body.refresh
          : sync.epoch !== result.body.sync.epoch;
      set(snapshot$, stale ? null : result.body.sync);
      if (changes === get(changes$)) {
        set(dirty$, false);
        const queued = get(queuedRemote$);
        set(queuedRemote$, null);
        if (queued?.sync && queued.sync.revision >= result.body.sync.revision) {
          await set(receive$, queued, signal);
        }
      }
    },
  );
  return { withRealtime, publish$, read$ };
}

interface DraftSubmission {
  readonly revision: number;
  readonly writers: Set<(canSave: boolean) => void>;
}

const readDraftPayload$ = command(
  async (
    { get, set },
    draft: DraftSignals,
    signal: AbortSignal,
  ): Promise<ChatThreadDraftRequest> => {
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
        return {
          ...info,
          filename: attachment.filename,
        };
      },
    );
    const payload = buildDraftPersistencePayload({
      input: get(draft.input$),
      editorDocument: set(draft.readEditorDocument$),
      restoredUserMessage: set(draft.peekRestoredUserMessage$),
      attachments,
      voiceClipIds: get(draft.voiceClipIds$),
    });
    return {
      draftUserMessage: withQuotedMediaDocument(
        payload.userMessage,
        get(draft.quotedMedia$),
      ),
      draftAttachments: payload.attachments,
    };
  },
);

/** Each workspace or thread draft owns its own debounce and cancellation state. */
export function createDraftSync(draft: DraftSignals, threadId: string | null) {
  const sending$ = state<DraftSubmission | null>(null);
  const pendingWrite$ = state<PendingDraftWrite | null>(null);
  const dirty$ = state(false);
  const changes$ = state(0);
  const creating$ =
    threadId === null ? null : optimisticChatThreadCreateUnsettled(threadId);
  const { withRealtime, publish$, read$ } = createLiveDraft(draft, threadId, {
    snapshot$: state<DraftSnapshot | null>(null),
    queuedRemote$: state<ChatThreadDraft | null>(null),
    pendingWrite$,
    dirty$,
    changes$,
  });
  // The non-realtime path reads only after the composer has ruled out local
  // input. Reuse a read within that lifetime, never across different panes.
  const initialReads = new WeakMap<AbortSignal, Promise<ChatThreadDraft>>();
  const readInitial$ = command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (creating$ && get(creating$)) {
      return Promise.resolve(null);
    }
    const current = initialReads.get(signal);
    if (current) {
      return current;
    }
    const request = set(read$, signal);
    initialReads.set(signal, request);
    return request;
  });
  const write$ = command(
    async ({ get, set }, action: "save" | "clear", signal: AbortSignal) => {
      if (action === "save" && get(sending$)) {
        return;
      }

      // The clear acknowledges the submitted version even if more text was
      // typed before the server accepted that message. A later edit stays
      // protected from remote snapshots until its own write is confirmed.
      const submission = action === "clear" ? get(sending$) : null;
      const changes = submission?.revision ?? get(changes$);
      let body: ChatThreadDraftRequest;
      if (action === "clear") {
        body = { draftUserMessage: null, draftAttachments: null };
      } else {
        signal.throwIfAborted();
        body = await set(readDraftPayload$, draft, signal);
        signal.throwIfAborted();
      }

      const fetchOptions = { signal };
      const features = await get(featureSwitches$);
      signal.throwIfAborted();
      if (features[FeatureSwitchKey.RealtimeDrafts]) {
        if (action === "save" && (get(sending$) || changes !== get(changes$))) {
          return;
        }
        // A change notification only needs the writer to release the
        // snapshot. The save caller alone owns its success or failure.
        const pending = { signal, readers: new Set<() => void>() };
        set(pendingWrite$, pending);
        return set(publish$, body, action, changes, signal).finally(() => {
          if (get(pendingWrite$) === pending) {
            set(pendingWrite$, null);
          }
          for (const resume of pending.readers) {
            resume();
          }
        });
      }
      if (creating$ && get(creating$)) {
        return;
      }
      if (threadId === null) {
        const client = get(apiClient$)(composerDraftContract);
        await accept(client.patch({ body, fetchOptions }), [204], signal);
      } else {
        const direction =
          body.draftUserMessage && get(draft.suggestionDirection$);
        if (direction?.direction_type === "preset") {
          body.suggestionPreset = direction;
        }
        const client = get(apiClient$)(chatThreadByIdContract);
        const args = { params: { id: threadId }, body, fetchOptions };
        await accept(client.patch(args), [204], signal);
      }
      signal.throwIfAborted();
      if (changes === get(changes$)) {
        set(dirty$, false);
      }
    },
  );
  const writes = scheduleDraftWrites({ write$, changes$, dirty$, sending$ });
  return {
    readInitial$,
    withRealtime(load$: Parameters<typeof withRealtime>[1]) {
      return withRealtime(writes.queueDraftSync$, load$);
    },
    // Programmatic prompts may precede the first editor change event.
    prepareLocalDraft$: command(({ set }) => {
      set(dirty$, true);
    }),
    hasUnsavedChanges$: computed((get) => {
      return (
        get(dirty$) || get(sending$) !== null || get(pendingWrite$) !== null
      );
    }),
    ...writes,
  };
}

const DRAFT_SAVE_DEBOUNCE_MS = 500;

function scheduleDraftWrites({
  write$,
  changes$,
  dirty$,
  sending$,
}: {
  write$: Command<Promise<void>, ["save" | "clear", AbortSignal]>;
  changes$: State<number>;
  dirty$: State<boolean>;
  sending$: State<DraftSubmission | null>;
}) {
  const reset$ = resetSignal();
  const debouncedWrite$ = debounceCommand(write$, DRAFT_SAVE_DEBOUNCE_MS);
  // Wait for a typing pause without aborting an in-flight realtime PUT,
  // whose receipt advances the Yjs baseline for the next edit.
  const waitLiveDebounce$ = debounceCommand(
    command((_ctx, _signal: AbortSignal) => {
      return undefined;
    }),
    DRAFT_SAVE_DEBOUNCE_MS,
  );
  // The draft can survive its editor. Give each owner its own serialized save
  // so a pending authentication request cannot block a later editor.
  const editorKeys = new WeakMap<AbortSignal, symbol>();
  const writeLive$ = throttleCommand(
    command(({ set }, _editor: symbol, signal: AbortSignal) => {
      return set(write$, "save", signal);
    }),
    0,
    (editor) => {
      return editor;
    },
  );
  const saveLiveDraft$ = command(({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    let editor = editorKeys.get(signal);
    if (!editor) {
      editor = Symbol();
      editorKeys.set(signal, editor);
    }
    return set(writeLive$, editor, signal);
  });
  return {
    queueDraftSync$: command(async ({ get, set }, signal: AbortSignal) => {
      signal.throwIfAborted();
      const revision = get(changes$) + 1;
      set(changes$, revision);
      set(dirty$, true);
      const features = await get(featureSwitches$);
      signal.throwIfAborted();
      if (features[FeatureSwitchKey.RealtimeDrafts]) {
        const sending = get(sending$);
        if (sending) {
          // Each edit owns its own write. Only the latest one can resume
          // when the previous document is released by the send command.
          const ready = createDeferredPromise<boolean>(signal);
          const resume = (canSave: boolean) => {
            if (!ready.settled()) {
              ready.resolve(canSave);
            }
          };
          sending.writers.add(resume);
          const canSave = await ready.promise.finally(() => {
            sending.writers.delete(resume);
          });
          signal.throwIfAborted();
          if (!canSave) {
            return;
          }
        }
        if (revision !== get(changes$)) {
          return;
        }
        await set(waitLiveDebounce$, set(reset$, signal));
        signal.throwIfAborted();
        if (revision === get(changes$)) {
          await set(saveLiveDraft$, signal);
        }
        return;
      }
      return set(debouncedWrite$, "save", set(reset$, signal));
    }),
    cancelDraftSync$: command(({ get, set }) => {
      set(changes$, (v) => {
        return v + 1;
      });
      for (const resume of get(sending$)?.writers ?? []) {
        resume(false);
      }
      set(sending$, { revision: get(changes$), writers: new Set() });
      set(dirty$, true);
      set(reset$);
    }),
    flushDraftClear$: command(
      async ({ get, set }, sent: Promise<void>, signal: AbortSignal) => {
        const sending = get(sending$);
        const boundary = sending?.revision ?? get(changes$);
        let canSave = false;
        using _sending = {
          [Symbol.dispose]() {
            if (get(sending$) !== sending) {
              return;
            }
            set(sending$, null);
            if (signal.aborted || (canSave && get(changes$) === boundary)) {
              set(dirty$, false);
            }
            for (const resume of sending?.writers ?? []) {
              resume(canSave && !signal.aborted);
            }
          },
        };
        const features = await get(featureSwitches$);
        signal.throwIfAborted();
        if (!features[FeatureSwitchKey.RealtimeDrafts]) {
          set(sending$, null);
          set(dirty$, false);
          set(reset$);
          return set(write$, "clear", signal);
        }
        // A rejected send leaves the same draft epoch available. Once
        // accepted, a failed clear must keep the draft dirty and block
        // writes against the previous epoch until reconciliation.
        canSave = true;
        await sent.finally(() => {
          signal.throwIfAborted();
        });
        signal.throwIfAborted();
        canSave = false;
        await set(write$, "clear", signal);
        signal.throwIfAborted();
        canSave = true;
      },
    ),
  };
}
