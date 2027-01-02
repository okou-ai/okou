import { command, computed, state, type Command, type Computed } from "ccstate";
import {
  MAX_STREAM_SAMPLES,
  startVoiceUpload,
} from "../voice-io/voice-upload.ts";
import { isNetworkRequestError } from "../../lib/network-error.ts";
import { apiClient$ } from "../api-client.ts";
import { uploadFileToStorage$ } from "./chat-draft.ts";
import {
  authenticatedIdentity$,
  authenticatedSessionKey$,
  currentWorkspaceIdentity$,
} from "../auth.ts";
import { onDomEventFn, onRef, resetSignal } from "../utils.ts";
import {
  readVoiceDraftRecording,
  readVoiceDraftAudio,
  MAX_WAV_SAMPLES,
  createVoiceDraftRecording,
  appendVoiceDraftSamples,
  deleteVoiceDraftRecording,
  type VoiceDraftRecordingRecord,
} from "../external/voice-draft-store.ts";
import { rootRecordingEnabled$ } from "../external/feature-switch.ts";
import { createVoiceDraftCaptureSignals } from "../voice-io/voice-draft-capture.ts";
import { audioInputAvailable$ } from "../voice-io/microphone.ts";
import {
  blurRootVoiceComposer$,
  discardRootVoiceRecording$,
  finishRootVoiceRecording$,
  focusRootVoiceComposer$,
  registerRootVoiceComposer$,
  rootVoiceActive$,
  rootVoiceCapture$,
  rootVoiceCaptureStarting$,
  rootVoiceFocusedComposerKey$,
  rootVoiceInvocation$,
  rootVoiceLevelSamples$,
  rootVoicePendingSends$,
  rootVoiceSampleLimit$,
  rootVoiceState$,
  startRootVoiceRecording$,
  unregisterRootVoiceComposer$,
  type RootVoiceComposerHandle,
} from "./root-voice-recording.ts";

export type ComposerVoiceInputStatus =
  "idle" | "recording" | "recorded" | "failed" | "discarding";
export type ComposerVoicePendingAction =
  "starting" | "uploading" | "discarding";
type ComposerVoiceAction = "toggle" | "finish-voice" | "discard";
type DeliverVoiceInputCommand = Command<
  Promise<void>,
  [readonly string[], AbortSignal]
>;
interface ComposerVoiceInputState {
  readonly status: "idle" | "recording" | "recorded";
  readonly recording: VoiceDraftRecordingRecord | null;
}
// The recording this composer last created, appended to, or removed under a
// storage key. Storage is only read for a key this composer has not changed.
interface OwnedVoiceDraftRecording {
  readonly key: string;
  readonly recording: VoiceDraftRecordingRecord | null;
}
export type ComposerVoiceInputSignals = ReturnType<
  typeof createComposerVoiceInputSignals
>;
export interface ComposerVoiceInputOwner {
  readonly signal: AbortSignal;
}

function createVoiceDraftData(draftTarget: string) {
  const keyFor = (identity: { userId: string; orgId: string }) => {
    return JSON.stringify([identity.userId, identity.orgId, draftTarget]);
  };
  const storageKey$ = computed(async (get): Promise<string> => {
    return keyFor(await get(authenticatedIdentity$));
  });
  const ownedRecording$ = state<OwnedVoiceDraftRecording | null>(null);
  // Keep restoration in one read. A separate mounted storage read could
  // reject unobserved when the composer loses its workspace.
  const currentRecording$ = computed(
    async (get): Promise<VoiceDraftRecordingRecord | null> => {
      const owner = get(authenticatedSessionKey$);
      const identity = await get(currentWorkspaceIdentity$);
      if (!owner || !identity) {
        return null;
      }
      const owned = get(ownedRecording$);
      const key = keyFor(identity);
      const recording =
        owned?.key === key
          ? owned.recording
          : await readVoiceDraftRecording(key);
      return get(authenticatedSessionKey$) === owner ? recording : null;
    },
  );
  const recording$ = computed(
    async (get): Promise<VoiceDraftRecordingRecord | null> => {
      const recording = await get(currentRecording$);
      return recording?.sampleCount ? recording : null;
    },
  );
  const capture = createVoiceDraftCaptureSignals();
  const upload$ = state<Awaited<ReturnType<typeof startVoiceUpload>>>(null);
  const resetUpload$ = resetSignal();
  const startUpload$ = command(
    async (
      { get, set },
      key: string,
      id: string,
      parentSignal: AbortSignal,
    ) => {
      const signal = set(resetUpload$, parentSignal);
      const upload = await startVoiceUpload(key, id, get(apiClient$), signal);
      signal.throwIfAborted();
      set(upload$, upload);
      return upload;
    },
  );
  const discardUpload$ = command(
    ({ get, set }, id: string, signal: AbortSignal) => {
      const upload = get(upload$);
      if (upload?.recordingId !== id) {
        return;
      }
      set(upload$, null);
      set(resetUpload$);
      upload.discard(signal);
    },
  );
  const state$ = computed(async (get): Promise<ComposerVoiceInputState> => {
    const active = get(capture.capture$);
    const restored = await get(recording$);
    return {
      status: active ? "recording" : restored ? "recorded" : "idle",
      recording: restored,
    };
  });
  return {
    storageKey$,
    startUpload$,
    discardUpload$,
    currentUpload$: computed((get) => {
      return get(upload$);
    }),
    currentRecording$,
    recording$,
    capture,
    state$,
    adoptRecording$: command(
      ({ set }, key: string, recording: VoiceDraftRecordingRecord) => {
        set(ownedRecording$, { key, recording });
      },
    ),
    releaseRecording$: command(({ set }, key: string) => {
      set(upload$, null);
      set(ownedRecording$, { key, recording: null });
    }),
    samplesAppended$: command(
      (
        { set },
        key: string,
        id: string,
        recording: VoiceDraftRecordingRecord,
      ) => {
        set(ownedRecording$, (owned) => {
          return owned?.recording?.id === id ? { key, recording } : owned;
        });
      },
    ),
  };
}

type VoiceDraftData = ReturnType<typeof createVoiceDraftData>;
type DeliverVoiceDraftCommand = Command<
  Promise<readonly string[] | undefined>,
  [AbortSignal]
>;

function createVoiceDraftDelivery(
  data: VoiceDraftData,
  deliverClips$: DeliverVoiceInputCommand,
) {
  const { recording$, storageKey$ } = data;
  return command(async ({ get, set }, signal: AbortSignal) => {
    const recording = await get(recording$);
    signal.throwIfAborted();
    if (!recording) {
      return;
    }
    const key = await get(storageKey$);
    signal.throwIfAborted();
    const upload = get(data.currentUpload$);
    let clipIds =
      upload?.recordingId === recording.id
        ? await upload.finish(recording, signal)
        : undefined;
    signal.throwIfAborted();
    // Long drafts cannot be sent as a single WAV. After a reload or an
    // expired upload, rebuild the clips from IndexedDB on explicit Send.
    if (!clipIds && recording.sampleCount > MAX_WAV_SAMPLES) {
      const restored = await set(data.startUpload$, key, recording.id, signal);
      signal.throwIfAborted();
      clipIds = await restored?.finish(recording, signal);
      signal.throwIfAborted();
    }
    if (!clipIds) {
      const blob = await readVoiceDraftAudio(key, recording, signal);
      signal.throwIfAborted();
      const file = new File([blob], "Voice recording.wav", {
        type: blob.type,
      });
      const uploaded = await set(
        uploadFileToStorage$,
        file,
        undefined,
        true,
        signal,
      );
      signal.throwIfAborted();
      clipIds = [uploaded.id];
    }
    await set(deliverClips$, clipIds, signal);
    signal.throwIfAborted();
    // Once the draft accepts this clip, a failed cleanup must not duplicate it.
    set(data.releaseRecording$, key);
    await deleteVoiceDraftRecording(key, recording.id);
    signal.throwIfAborted();
    return clipIds;
  });
}

function createVoiceDraftMutations(
  data: VoiceDraftData,
  deliver$: DeliverVoiceDraftCommand,
) {
  const { currentRecording$, storageKey$, capture } = data;
  const discard$ = command(async ({ get, set }, signal: AbortSignal) => {
    // Discarding mid-recording stops the microphone first, so no later chunk
    // is appended to the recording being removed. That recording may not
    // have stored its first chunk yet, and it is removed all the same.
    set(capture.cancel$);
    const recording = await get(currentRecording$);
    signal.throwIfAborted();
    if (!recording) {
      return;
    }
    const key = await get(storageKey$);
    signal.throwIfAborted();
    set(data.discardUpload$, recording.id, signal);
    await deleteVoiceDraftRecording(key, recording.id);
    signal.throwIfAborted();
    set(data.releaseRecording$, key);
  });
  const start$ = command(async ({ get, set }, signal: AbortSignal) => {
    const key = await get(storageKey$);
    signal.throwIfAborted();
    const id = crypto.randomUUID();
    const recording = await createVoiceDraftRecording(key, id);
    signal.throwIfAborted();
    set(data.adoptRecording$, key, recording);
    if (recording.id !== id) {
      return;
    }
    const upload = await set(data.startUpload$, key, id, signal);
    const sampleLimit = upload ? MAX_STREAM_SAMPLES : MAX_WAV_SAMPLES;
    signal.throwIfAborted();
    // The encoder is allocated before permission and device setup can fail.
    using pendingUpload = {
      started: false,
      [Symbol.dispose]() {
        if (!this.started && !signal.aborted) {
          set(data.discardUpload$, id, signal);
        }
      },
    };
    const result = await set(
      capture.start$,
      {
        append: async (samples, sequence) => {
          const { recording: appended, batch } = await appendVoiceDraftSamples(
            key,
            id,
            sequence,
            samples,
            sampleLimit,
          );
          signal.throwIfAborted();
          set(data.samplesAppended$, key, id, appended);
          upload?.push(batch, appended.chunkCount);
          if (appended.sampleCount >= sampleLimit) {
            set(capture.cancel$);
          }
        },
      },
      signal,
    );
    signal.throwIfAborted();
    pendingUpload.started = result?.status !== "permission-denied";
    return result;
  });
  const finish$ = command(async ({ get, set }, signal: AbortSignal) => {
    // Flush the microphone independently of the outstanding PATCH. Only a
    // lost response can be replayed on Send. Surface a server rejection.
    const [captured, staged] = await Promise.allSettled([
      set(capture.finish$, signal),
      get(data.currentUpload$)?.takePending(),
    ]);
    signal.throwIfAborted();
    if (captured.status === "rejected") {
      throw captured.reason;
    }
    if (staged.status === "rejected" && !isNetworkRequestError(staged.reason)) {
      throw staged.reason;
    }
    const clipIds = await set(deliver$, signal);
    return clipIds ? ({ status: "delivered", clipIds } as const) : undefined;
  });
  return { start$, finish$, discard$ };
}

function watchDesktopWindow(
  change: (visible: boolean) => void,
  signal: AbortSignal,
) {
  const desktop = window.okouDesktop;
  if (!desktop) {
    return;
  }
  // On macOS an open but occluded window can have a hidden document.
  // Prefer the window snapshot and use page visibility on older clients.
  if (desktop.onWindowVisibilityChange) {
    const unsubscribe = desktop.onWindowVisibilityChange(change);
    signal.addEventListener("abort", unsubscribe, { once: true });
    return;
  }
  const update = () => {
    change(document.visibilityState === "visible");
  };
  document.addEventListener("visibilitychange", update, { signal });
  update();
}

interface RootVoiceBinding {
  readonly key: string;
  readonly draftTarget: string;
  readonly threadId: string | undefined;
  readonly deliverClips$: DeliverVoiceInputCommand;
  readonly focusEditor$: Command<void, []> | undefined;
}

function createRootVoiceComposerRef(
  rootBinding: RootVoiceBinding,
  onHandleChange$: Command<void, [RootVoiceComposerHandle | null]>,
) {
  return onRef(
    command(({ set }, element: HTMLElement, signal: AbortSignal) => {
      const handle: RootVoiceComposerHandle = {
        key: rootBinding.key,
        draftTarget: rootBinding.draftTarget,
        threadId: rootBinding.threadId,
        element,
      };
      set(onHandleChange$, handle);
      set(registerRootVoiceComposer$, handle);
      element.addEventListener(
        "focusin",
        onDomEventFn(() => {
          set(focusRootVoiceComposer$, handle);
        }),
        { signal },
      );
      element.addEventListener(
        "focusout",
        onDomEventFn((event: FocusEvent) => {
          const nextTarget = event.relatedTarget;
          if (nextTarget instanceof Node && element.contains(nextTarget)) {
            return;
          }
          set(blurRootVoiceComposer$, rootBinding.key);
        }),
        { signal },
      );
      signal.addEventListener(
        "abort",
        () => {
          set(unregisterRootVoiceComposer$, rootBinding.key);
          set(onHandleChange$, null);
        },
        { once: true },
      );
    }),
  );
}

function createRootVoiceRunAction(
  rootBinding: RootVoiceBinding,
  currentRoot$: Computed<RootVoiceComposerHandle | null>,
) {
  return command(
    async (
      { get, set },
      action: ComposerVoiceAction,
      parentSignal: AbortSignal,
    ) => {
      parentSignal.throwIfAborted();
      if (action === "discard") {
        await set(discardRootVoiceRecording$, parentSignal);
        return undefined;
      }
      if (action === "finish-voice") {
        return await set(
          finishRootVoiceRecording$,
          rootBinding.deliverClips$,
          parentSignal,
        );
      }
      const handle = get(currentRoot$);
      if (handle) {
        set(focusRootVoiceComposer$, handle);
        if (rootBinding.focusEditor$) {
          set(rootBinding.focusEditor$);
        }
      }
      if (get(rootVoiceActive$)) {
        return undefined;
      }
      return await set(startRootVoiceRecording$, parentSignal);
    },
  );
}

interface ComposerVoiceInvocation {
  readonly action: ComposerVoicePendingAction;
  readonly active: boolean;
}

function createEffectiveVoiceInvocation(
  localInvocation$: Computed<ComposerVoiceInvocation | null>,
  rootBinding: Pick<RootVoiceBinding, "key" | "draftTarget">,
) {
  return computed((get) => {
    if (!get(rootRecordingEnabled$)) {
      return get(localInvocation$);
    }
    if (get(rootVoicePendingSends$).has(rootBinding.draftTarget)) {
      return { action: "uploading" as const, active: true };
    }
    if (get(rootVoiceFocusedComposerKey$) !== rootBinding.key) {
      return null;
    }
    const rootInvocation = get(rootVoiceInvocation$);
    if (rootInvocation?.action === "uploading" && rootInvocation.active) {
      return null;
    }
    return rootInvocation;
  });
}

function createVoiceActionBindings(
  data: VoiceDraftData,
  mutations: ReturnType<typeof createVoiceDraftMutations>,
  rootBinding: RootVoiceBinding,
) {
  const { capture } = data;
  const { start$, finish$, discard$ } = mutations;
  const internalOwner$ = state<ComposerVoiceInputOwner | null>(null);
  const resetOwner$ = resetSignal();
  const resetStart$ = resetSignal();
  const windowVisible$ = state(true);
  const owner$ = computed((get) => {
    return get(internalOwner$);
  });
  // The footer uses the last action to explain local recording failures.
  // Only a live invocation should keep Desktop from refreshing.
  const invocation$ = state<ComposerVoiceInvocation | null>(null);
  const localInvocation$ = computed((get) => {
    return get(invocation$);
  });
  const root$ = state<RootVoiceComposerHandle | null>(null);
  const currentRoot$ = computed((get) => {
    return get(root$);
  });
  const setRootHandle$ = command(
    ({ set }, handle: RootVoiceComposerHandle | null) => {
      set(root$, handle);
    },
  );
  const runRoot$ = createRootVoiceRunAction(rootBinding, currentRoot$);
  // The page or forward-target command owns cancellation, independently of
  // whether React currently mounts this composer's controls.
  const setup$ = command(({ get, set }, parentSignal: AbortSignal) => {
    parentSignal.throwIfAborted();
    const signal = set(resetOwner$, parentSignal);
    const owner = { signal };
    set(internalOwner$, owner);
    watchDesktopWindow(
      onDomEventFn(async (visible: boolean) => {
        set(windowVisible$, visible);
        if (visible || get(rootRecordingEnabled$)) {
          return;
        }
        const invocation = get(invocation$);
        if (get(capture.capture$)) {
          // Flush only to the draft. Sending requires a click.
          get(data.currentUpload$)?.stopStaging();
          await set(capture.finish$, signal);
        } else if (invocation?.active && invocation.action === "starting") {
          // Cover both draft setup and a permission prompt that outlives the window.
          set(invocation$, null);
          set(resetStart$);
        }
      }),
      signal,
    );
    signal.addEventListener(
      "abort",
      () => {
        if (get(internalOwner$) === owner) {
          set(capture.cancel$);
          set(internalOwner$, null);
          set(invocation$, null);
        }
      },
      { once: true },
    );
  });
  const run$ = command(
    async (
      { get, set },
      action: ComposerVoiceAction,
      parentSignal: AbortSignal,
    ) => {
      if (get(rootRecordingEnabled$)) {
        return await set(runRoot$, action, parentSignal);
      }
      const owner = get(owner$);
      if (!owner || !get(audioInputAvailable$)) {
        return;
      }
      const signal = AbortSignal.any([owner.signal, parentSignal]);
      signal.throwIfAborted();
      const stopCapture = action === "toggle" && get(capture.capture$) !== null;
      const pending: ComposerVoicePendingAction =
        action === "discard"
          ? "discarding"
          : action === "finish-voice" || stopCapture
            ? "uploading"
            : "starting";
      if (pending === "starting" && !get(windowVisible$)) {
        return;
      }
      const invocation = { action: pending, active: true };
      set(invocation$, invocation);
      const operation =
        pending === "discarding"
          ? set(discard$, signal)
          : pending === "starting"
            ? set(start$, set(resetStart$, signal))
            : set(finish$, signal);
      const result = await operation.finally(() => {
        if (get(invocation$) === invocation) {
          set(invocation$, { action: pending, active: false });
        }
      });
      signal.throwIfAborted();
      return result ?? undefined;
    },
  );
  const setRootRef$ = createRootVoiceComposerRef(rootBinding, setRootHandle$);
  // The global shortcut activates the same enabled control as a click, so it
  // shares the command's loadable state and cannot bypass disabled UI.
  const toggle$ = command(({ get }) => {
    get(root$)
      ?.element.querySelector<HTMLButtonElement>("[data-composer-voice-toggle]")
      ?.click();
  });
  const effectiveInvocation$ = createEffectiveVoiceInvocation(
    localInvocation$,
    rootBinding,
  );
  return {
    owner$,
    invocation$: effectiveInvocation$,
    setup$,
    run$,
    setRootRef$,
    toggle$,
  };
}

export function createComposerVoiceInputSignals(
  deliverClips$: DeliverVoiceInputCommand,
  draftTarget: string,
  options?: {
    readonly threadId?: string;
    readonly focusEditor$?: Command<void, []>;
  },
) {
  const key = crypto.randomUUID();
  const data = createVoiceDraftData(draftTarget);
  const deliver$ = createVoiceDraftDelivery(data, deliverClips$);
  const actions = createVoiceActionBindings(
    data,
    createVoiceDraftMutations(data, deliver$),
    {
      key,
      draftTarget,
      threadId: options?.threadId,
      deliverClips$,
      focusEditor$: options?.focusEditor$,
    },
  );
  const isFocusedRoot$ = computed((get) => {
    return (
      get(rootRecordingEnabled$) && get(rootVoiceFocusedComposerKey$) === key
    );
  });
  const pendingSend$ = computed((get) => {
    if (!get(rootRecordingEnabled$)) {
      return undefined;
    }
    return get(rootVoicePendingSends$).get(draftTarget);
  });
  const state$ = computed(async (get): Promise<ComposerVoiceInputState> => {
    if (!get(rootRecordingEnabled$)) {
      return await get(data.state$);
    }
    if (!get(isFocusedRoot$)) {
      return { status: "idle", recording: null };
    }
    return await get(rootVoiceState$);
  });
  return {
    // A mounted footer retains async read snapshots only within this owner.
    key,
    ...actions,
    state$,
    capture$: computed((get) => {
      if (!get(rootRecordingEnabled$)) {
        return get(data.capture.capture$);
      }
      return get(isFocusedRoot$) ? get(rootVoiceCapture$) : null;
    }),
    sampleLimit$: computed((get) => {
      if (!get(rootRecordingEnabled$)) {
        return get(data.currentUpload$) ? MAX_STREAM_SAMPLES : MAX_WAV_SAMPLES;
      }
      return get(rootVoiceSampleLimit$);
    }),
    captureStarting$: computed((get) => {
      if (!get(rootRecordingEnabled$)) {
        return get(data.capture.starting$);
      }
      return get(isFocusedRoot$) ? get(rootVoiceCaptureStarting$) : false;
    }),
    voiceLevelSamples$: computed((get) => {
      if (!get(rootRecordingEnabled$)) {
        return get(data.capture.voiceLevelSamples$);
      }
      const pending = get(pendingSend$);
      if (pending) {
        return pending.samples;
      }
      return get(isFocusedRoot$)
        ? get(rootVoiceLevelSamples$)
        : get(data.capture.voiceLevelSamples$);
    }),
    pendingDurationMs$: computed((get) => {
      return get(pendingSend$)?.durationMs;
    }),
  };
}
