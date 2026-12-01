import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { MAX_ATTACHMENT_UPLOAD_BYTES } from "@okouai/core/upload-limits";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import type { WhiteboardScene } from "../../lib/whiteboard-runtime.ts";
import { authenticatedIdentity$, authenticatedSessionKey$ } from "../auth.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "../chat-page/chat-thread-pane-state.ts";
import {
  readWhiteboardDraft,
  writeWhiteboardDraft,
  type WhiteboardDraftRecord,
} from "../external/whiteboard-store.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { rootSignal$ } from "../root-signal.ts";
import { isAbortError, resetSignal } from "../utils.ts";
import type { ChatAttachment } from "./chat-draft.ts";
import type { ComposerSignals } from "./composer-signals.ts";

type WhiteboardExporter = () => Promise<Blob>;

export interface WhiteboardSignals {
  readonly threadId?: string;
  readonly scene$: Computed<Promise<WhiteboardScene | null>>;
  readonly hasContent$: Computed<boolean>;
  readonly submitted$: Computed<boolean>;
  readonly open$: Command<Promise<void>, [AbortSignal]>;
  readonly close$: Command<Promise<void>, [AbortSignal]>;
  readonly change$: Command<Promise<void>, [WhiteboardScene, AbortSignal]>;
  readonly registerExporter$: Command<void, [WhiteboardExporter | null]>;
  readonly submit$: Command<Promise<void>, [AbortSignal]>;
  readonly fullscreen$: Computed<boolean>;
  readonly toggleFullscreen$: Command<void, []>;
}

interface WhiteboardOptions {
  readonly threadId?: string;
  readonly draft: Pick<
    ComposerSignals["draft"],
    "attachments$" | "uploadAttachment$" | "removeAttachment$"
  >;
  readonly focus$?: Command<void, []>;
}

interface OwnedWhiteboardDraft {
  readonly key: string;
  readonly account: string;
  readonly record: WhiteboardDraftRecord;
}

interface WhiteboardSession {
  readonly key?: string;
  readonly signal: AbortSignal;
}

interface WhiteboardWrite {
  readonly key: string;
  readonly record: WhiteboardDraftRecord | null;
}

interface NewChatWhiteboardOwner {
  readonly account: string;
  readonly signals: WhiteboardSignals;
  readonly document$: Computed<Promise<WhiteboardWrite>>;
  readonly pause$: Command<void, []>;
  readonly clear$: Command<void, []>;
}

const internalActiveWhiteboard$ = state<{
  readonly signals: WhiteboardSignals;
  readonly account: string;
} | null>(null);
const newChatOwner$ = state<NewChatWhiteboardOwner | null>(null);
const pendingHandoff$ = state<{
  readonly threadId: string;
  readonly account: string;
} | null>(null);

export const activeWhiteboard$ = computed((get): WhiteboardSignals | null => {
  const active = get(internalActiveWhiteboard$);
  return active?.account === get(authenticatedSessionKey$)
    ? active.signals
    : null;
});

export const activeWhiteboardFullscreen$ = computed((get): boolean => {
  const active = get(activeWhiteboard$);
  return active ? get(active.fullscreen$) : false;
});

/** Switching sidebars is not an active close of the editing session. */
export const dismissWhiteboard$ = command(({ set }) => {
  set(internalActiveWhiteboard$, null);
});

// A bounded shared chain orders writes even across two composers for one key.
const pendingWrite$ = state<Promise<void>>(Promise.resolve());
const writeNext$ = command(
  async (
    { get },
    previous: Promise<void>,
    request: WhiteboardWrite,
    latest$: State<WhiteboardWrite | null> | null,
    signal: AbortSignal,
  ) => {
    // A failed write is reported to its caller, without poisoning a later clear.
    await Promise.allSettled([previous]);
    signal.throwIfAborted();
    if (request.record !== null && latest$ && get(latest$) !== request) {
      return;
    }
    await writeWhiteboardDraft(request.key, request.record);
    signal.throwIfAborted();
  },
);
const persist$ = command(
  (
    { get, set },
    request: WhiteboardWrite,
    latest$: State<WhiteboardWrite | null> | null,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const write = set(writeNext$, get(pendingWrite$), request, latest$, signal);
    set(pendingWrite$, write);
    return write;
  },
);

function sceneHasContent(scene: WhiteboardScene | null): boolean {
  return (
    scene?.elements.some((element) => {
      return !element.isDeleted;
    }) ?? false
  );
}

function whiteboardKey(
  userId: string,
  orgId: string,
  threadId?: string,
): string {
  return JSON.stringify([userId, orgId, threadId ?? "new-chat"]);
}

function createWhiteboardSave(ownedDraft$: State<OwnedWhiteboardDraft | null>) {
  const latestWrite$ = state<WhiteboardWrite | null>(null);
  const save$ = command(
    async (
      { get, set },
      record: WhiteboardDraftRecord | null,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      const owned = get(ownedDraft$);
      if (!owned) {
        throw new Error("The whiteboard draft has not loaded");
      }
      const request = { key: owned.key, record };
      set(latestWrite$, request);
      const [result] = await Promise.allSettled([
        set(persist$, request, latestWrite$, signal),
      ]);
      signal.throwIfAborted();
      if (result.status === "rejected") {
        toast.error(
          i18n.t(($) => {
            return $.chat.whiteboard.localSaveFailed;
          }),
        );
        throw result.reason;
      }
    },
  );
  return { latestWrite$, save$ };
}

function createWhiteboardState(threadId?: string) {
  const ownedDraft$ = state<OwnedWhiteboardDraft | null>(null);
  const session$ = state<WhiteboardSession | null>(null);
  const exporter$ = state<WhiteboardExporter | null>(null);
  const internalFullscreen$ = state(false);
  const generation$ = state(0);
  const resetSession$ = resetSignal();
  const resetExport$ = resetSignal();
  const { latestWrite$, save$ } = createWhiteboardSave(ownedDraft$);
  const pendingSubmission$ = state<Promise<void>>(Promise.resolve());
  const previousAttachment$ = state<ChatAttachment | null>(null);
  const draftReadRevision$ = state(0);
  const reloadDraft$ = command(({ set }) => {
    set(draftReadRevision$, (revision) => {
      return revision + 1;
    });
  });
  const storageKey$ = computed(async (get): Promise<string> => {
    get(authenticatedSessionKey$);
    const identity = await get(authenticatedIdentity$);
    return whiteboardKey(identity.userId, identity.orgId, threadId);
  });
  const storedDraft$ = computed(async (get) => {
    get(draftReadRevision$);
    return await readWhiteboardDraft(await get(storageKey$));
  });
  const document$ = computed(async (get) => {
    const key = await get(storageKey$);
    const owned = get(ownedDraft$);
    return {
      key,
      record:
        owned?.key === key
          ? owned.record
          : ((await get(storedDraft$)) ?? { scene: null, submitted: false }),
    };
  });
  // Excalidraw owns live scene updates. Feeding autosaves back into initialData
  // changes its props and triggers another onChange/componentDidUpdate cycle.
  const initialDocument$ = state<Promise<WhiteboardWrite>>(
    Promise.resolve({ key: "", record: null }),
  );
  const scene$ = computed(async (get): Promise<WhiteboardScene | null> => {
    return (await get(initialDocument$)).record?.scene ?? null;
  });
  const hasContent$ = computed((get): boolean => {
    const owned = get(ownedDraft$);
    return (
      owned?.account === get(authenticatedSessionKey$) &&
      sceneHasContent(owned.record.scene)
    );
  });
  const submitted$ = computed((get): boolean => {
    const owned = get(ownedDraft$);
    return (
      owned?.account === get(authenticatedSessionKey$) && owned.record.submitted
    );
  });
  const fullscreen$ = computed((get) => {
    return get(internalFullscreen$);
  });
  const toggleFullscreen$ = command(({ set }) => {
    set(internalFullscreen$, (fullscreen) => {
      return !fullscreen;
    });
  });
  const registerExporter$ = command(
    ({ set }, exporter: WhiteboardExporter | null) => {
      set(exporter$, () => {
        return exporter;
      });
    },
  );
  const pause$ = command(({ set }) => {
    set(resetSession$);
    set(resetExport$);
    set(session$, null);
    set(exporter$, null);
    set(internalFullscreen$, false);
    set(latestWrite$, null);
  });
  const clear$ = command(({ get, set }) => {
    const owned = get(ownedDraft$);
    if (owned) {
      set(ownedDraft$, {
        ...owned,
        record: { scene: null, submitted: false },
      });
    }
    set(generation$, (generation) => {
      return generation + 1;
    });
    set(previousAttachment$, null);
    set(latestWrite$, null);
  });
  return {
    ownedDraft$,
    session$,
    exporter$,
    internalFullscreen$,
    generation$,
    resetSession$,
    resetExport$,
    pendingSubmission$,
    previousAttachment$,
    reloadDraft$,
    initialDocument$,
    document$,
    scene$,
    hasContent$,
    submitted$,
    fullscreen$,
    toggleFullscreen$,
    registerExporter$,
    pause$,
    clear$,
    save$,
  };
}

type WhiteboardState = ReturnType<typeof createWhiteboardState>;

function createSnapshotCommand(
  options: WhiteboardOptions,
  state: WhiteboardState,
) {
  const { draft } = options;
  const { ownedDraft$, generation$, previousAttachment$, save$ } = state;
  return command(
    async ({ get, set }, blob: Blob, key: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (blob.size > MAX_ATTACHMENT_UPLOAD_BYTES) {
        toast.error(
          i18n.t(($) => {
            return $.chat.whiteboard.submitFailed;
          }),
        );
        throw new Error(
          "The whiteboard image exceeds the attachment size limit",
        );
      }
      const owned = get(ownedDraft$);
      if (!owned || owned.key !== key) {
        return;
      }
      const generation = get(generation$);
      const before = get(draft.attachments$);
      const file = new File([blob], "Whiteboard.png", { type: "image/png" });
      // The placeholder is inserted synchronously, but success requires upload.
      // Upload uses the ordinary attachment root owner, not the editor/page owner.
      const upload = set(draft.uploadAttachment$, file, get(rootSignal$));
      const attachment = get(draft.attachments$).find((candidate) => {
        return !before.includes(candidate);
      });
      const [uploaded] = await Promise.allSettled([upload]);
      signal.throwIfAborted();
      if (uploaded.status === "rejected") {
        if (attachment && get(draft.attachments$).includes(attachment)) {
          set(draft.removeAttachment$, attachment);
        }
        toast.error(
          i18n.t(($) => {
            return $.chat.whiteboard.submitFailed;
          }),
        );
        throw uploaded.reason;
      }
      if (!attachment || !get(draft.attachments$).includes(attachment)) {
        return;
      }
      // An explicit clear starts a new editing session. A late upload may finish,
      // but must not clear/replace an image from that new session or revive a scene.
      if (generation !== get(generation$)) {
        return;
      }
      const previous = get(previousAttachment$);
      if (previous && get(draft.attachments$).includes(previous)) {
        set(draft.removeAttachment$, previous);
      }
      set(previousAttachment$, attachment);
      const current = get(ownedDraft$);
      if (
        current?.key === key &&
        current.account === get(authenticatedSessionKey$)
      ) {
        const record = { ...current.record, submitted: true };
        set(ownedDraft$, { ...current, record });
        toast.success(
          i18n.t(($) => {
            return $.chat.whiteboard.submitted;
          }),
        );
        await set(save$, record, signal);
      }
    },
  );
}

function createWhiteboardEditing(
  options: WhiteboardOptions,
  state: WhiteboardState,
  active$: Computed<boolean>,
) {
  const {
    session$,
    ownedDraft$,
    exporter$,
    hasContent$,
    resetExport$,
    pendingSubmission$,
    save$,
  } = state;
  const insertSnapshot$ = createSnapshotCommand(options, state);
  const change$ = command(
    async ({ get, set }, scene: WhiteboardScene, signal: AbortSignal) => {
      signal.throwIfAborted();
      const session = get(session$);
      const owned = get(ownedDraft$);
      if (
        !session?.key ||
        !owned ||
        owned.account !== get(authenticatedSessionKey$) ||
        !get(active$)
      ) {
        return;
      }
      session.signal.throwIfAborted();
      const record = { ...owned.record, scene };
      set(ownedDraft$, { ...owned, record });
      // Queued older snapshots coalesce; close saves the final in-memory record.
      await set(save$, record, signal);
    },
  );
  const submit$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const session = get(session$);
    const exporter = get(exporter$);
    if (!session?.key || !exporter || !get(hasContent$) || !get(active$)) {
      return;
    }
    const owner = set(resetExport$, signal, session.signal);
    const [exported] = await Promise.allSettled([exporter()]);
    signal.throwIfAborted();
    owner.throwIfAborted();
    if (exported.status === "rejected") {
      if (!isAbortError(exported.reason)) {
        toast.error(
          i18n.t(($) => {
            return $.chat.whiteboard.submitFailed;
          }),
        );
      }
      throw exported.reason;
    }
    // Serialize insertion without cancelling a PNG that already belongs to draft.
    await Promise.allSettled([get(pendingSubmission$)]);
    signal.throwIfAborted();
    owner.throwIfAborted();
    if (!get(active$) || get(session$) !== session) {
      return;
    }
    const submission = set(
      insertSnapshot$,
      exported.value,
      session.key,
      signal,
    );
    set(pendingSubmission$, submission);
    await submission;
  });
  return { change$, submit$ };
}

export function createWhiteboardSignals(
  options: WhiteboardOptions,
): WhiteboardSignals {
  const state = createWhiteboardState(options.threadId);
  const {
    ownedDraft$,
    session$,
    document$,
    resetSession$,
    pause$,
    clear$,
    save$,
  } = state;
  const active$ = computed((get) => {
    return get(activeWhiteboard$) === signals;
  });
  const editing = createWhiteboardEditing(options, state, active$);
  const open$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const wasActive = get(active$);
    const currentSession = get(session$);
    if (wasActive && currentSession?.key && !currentSession.signal.aborted) {
      return;
    }
    const account = get(authenticatedSessionKey$);
    if (!account) {
      throw new Error(
        "An authenticated session is required for the whiteboard",
      );
    }
    if (!wasActive) {
      set(pause$);
    }
    set(state.reloadDraft$);
    const owner = set(resetSession$, signal);
    set(session$, {
      key: wasActive ? currentSession?.key : undefined,
      signal: owner,
    });
    for (const thread of [get(currentLeftThread$), get(currentRightThread$)]) {
      if (thread) {
        set(thread.sidebar.dismiss$);
      }
    }
    set(internalActiveWhiteboard$, { signals, account });
    if (options.threadId === undefined) {
      set(newChatOwner$, { account, signals, document$, pause$, clear$ });
    }
    const openingDocument = get(document$);
    set(state.initialDocument$, openingDocument);
    const document = await openingDocument;
    signal.throwIfAborted();
    owner.throwIfAborted();
    if (!get(active$)) {
      return;
    }
    set(ownedDraft$, { ...document, account });
    set(session$, { key: document.key, signal: owner });
  });
  const close$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (!get(active$)) {
      return;
    }
    const account = get(authenticatedSessionKey$);
    if (!account) {
      return;
    }
    set(dismissWhiteboard$);
    set(pause$);
    const owner = set(resetSession$, signal);
    const owned = get(ownedDraft$);
    const document = owned?.account === account ? owned : await get(document$);
    owner.throwIfAborted();
    if (account !== get(authenticatedSessionKey$)) {
      return;
    }
    if (document.record.submitted) {
      set(clear$);
      await set(save$, null, signal);
    } else {
      set(ownedDraft$, { ...document, account });
      await set(save$, document.record, signal);
    }
    owner.throwIfAborted();
    if (options.focus$) {
      set(options.focus$);
    }
  });
  const signals: WhiteboardSignals = {
    threadId: options.threadId,
    scene$: state.scene$,
    hasContent$: state.hasContent$,
    submitted$: state.submitted$,
    open$,
    close$,
    ...editing,
    registerExporter$: state.registerExporter$,
    fullscreen$: state.fullscreen$,
    toggleFullscreen$: state.toggleFullscreen$,
  };
  return signals;
}

const transferNewChatWhiteboard$ = command(
  async ({ get, set }, threadId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const account = get(authenticatedSessionKey$);
    if (!account) {
      return;
    }
    const features = await get(featureSwitches$);
    signal.throwIfAborted();
    if (!features[FeatureSwitchKey.ChatWhiteboard]) {
      return;
    }
    const identity = await get(authenticatedIdentity$);
    signal.throwIfAborted();
    const owner = get(newChatOwner$);
    const source = owner?.account === account ? owner : null;
    const key = whiteboardKey(identity.userId, identity.orgId);
    const document = source
      ? await get(source.document$)
      : { key, record: await readWhiteboardDraft(key) };
    signal.throwIfAborted();
    if (
      account !== get(authenticatedSessionKey$) ||
      get(newChatOwner$) !== owner ||
      !sceneHasContent(document.record?.scene ?? null)
    ) {
      return;
    }
    const visible = source && get(activeWhiteboard$) === source.signals;
    if (source) {
      set(source.pause$);
    }
    if (visible) {
      set(dismissWhiteboard$);
    }
    const destination = whiteboardKey(
      identity.userId,
      identity.orgId,
      threadId,
    );
    await set(
      persist$,
      { key: destination, record: document.record },
      null,
      signal,
    );
    if (visible) {
      set(pendingHandoff$, { threadId, account });
    }
    // Reopening publishes a new owner synchronously, before its async scene read.
    // Never delete or clear a source editing session newer than our snapshot.
    if (get(newChatOwner$) !== owner) {
      return;
    }
    await set(persist$, { key, record: null }, null, signal);
    if (get(newChatOwner$) !== owner) {
      return;
    }
    if (source) {
      set(source.clear$);
      set(newChatOwner$, null);
    }
  },
);

/** Local persistence cannot turn an already accepted message into a failed send. */
export const handoffNewChatWhiteboard$ = command(
  async ({ set }, threadId: string, signal: AbortSignal) => {
    const [result] = await Promise.allSettled([
      set(transferNewChatWhiteboard$, threadId, signal),
    ]);
    if (signal.aborted) {
      return;
    }
    if (result.status === "rejected" && !isAbortError(result.reason)) {
      toast.error(
        i18n.t(($) => {
          return $.chat.whiteboard.localSaveFailed;
        }),
      );
    }
  },
);

export const adoptThreadWhiteboard$ = command(
  async ({ get, set }, target: WhiteboardSignals, signal: AbortSignal) => {
    signal.throwIfAborted();
    const pending = get(pendingHandoff$);
    const matchingHandoff =
      pending !== null &&
      pending.account === get(authenticatedSessionKey$) &&
      pending.threadId === target.threadId;
    // Same-thread route setup keeps the editor graph but replaces its page owner.
    if (get(activeWhiteboard$) !== target && !matchingHandoff) {
      return;
    }
    await set(target.open$, signal);
    if (matchingHandoff && get(pendingHandoff$) === pending) {
      set(pendingHandoff$, null);
    }
  },
);
