import { command, computed, state, type Command } from "ccstate";
import type { VoiceIoEditorContext } from "@okouai/api-contracts/contracts/voice-io-transcribe";
import { toast } from "@okouai/ui/components/ui/sonner";
import { composerVoiceOnly$ } from "../external/feature-switch.ts";
import { startVoiceUpload } from "../voice-io/voice-upload.ts";
import { apiClient$ } from "../api-client.ts";
import { uploadFileToStorage$ } from "./chat-draft.ts";
import { i18n } from "../../i18n/index.ts";
import {
  authenticatedIdentity$,
  authenticatedSessionKey$,
  currentWorkspaceIdentity$,
} from "../auth.ts";
import { logger } from "../log.ts";
import { onDomEventFn, onRef, resetSignal, settle } from "../utils.ts";
import {
  readVoiceDraftRecording,
  readVoiceDraftAudio,
  MAX_VOICE_MESSAGE_SAMPLES,
  createVoiceDraftRecording,
  appendVoiceDraftSamples,
  deleteVoiceDraftRecording,
  type VoiceDraftRecordingRecord,
} from "../external/voice-draft-store.ts";
import { createVoiceDraftTranscriptionSignals } from "../voice-io/voice-draft-transcription.ts";
import { createVoiceDraftCaptureSignals } from "../voice-io/voice-draft-capture.ts";
import {
  audioInputAvailable$,
  audioInputQuota$,
  openAudioInputQuotaRecovery$,
} from "../voice-io/voice-io-stt.ts";

const L = logger("Composer:VoiceDraft");
export type ComposerVoiceInputStatus =
  "idle" | "recording" | "transcribing" | "recorded" | "failed" | "discarding";
export type ComposerVoiceDeliveryMode = "text" | "voice";
export type ComposerVoicePendingAction =
  "starting" | "transcribing" | "uploading" | "discarding";
type ComposerVoiceAction =
  "toggle" | "finish-text" | "finish-voice" | "discard";
type DeliverVoiceInputCommand = Command<Promise<void>, [string, AbortSignal]>;
interface ComposerVoiceInputState {
  readonly status: "idle" | "recording" | "recorded";
  readonly recording: VoiceDraftRecordingRecord | null;
  readonly message?: string;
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

// Local audio/storage failures need a recovery message. API errors belong to
// accept and must propagate directly to the action's loadable.
async function withRecordingFailureToast<T>(
  operation: Promise<T>,
  message: string,
  signal: AbortSignal,
): Promise<T> {
  // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
  const result = await settle(operation, signal);
  if (result.ok) {
    return result.value;
  }
  L.error("Local voice recording operation failed", result.error);
  toast.error(message);
  throw result.error;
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
    async ({ get, set }, id: string, parentSignal: AbortSignal) => {
      const signal = set(resetUpload$, parentSignal);
      const upload = await startVoiceUpload(id, get(apiClient$), signal);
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
  const providerUnavailable$ = state<{
    readonly recordingId: string;
    readonly message: string;
  } | null>(null);
  const state$ = computed(async (get): Promise<ComposerVoiceInputState> => {
    const active = get(capture.capture$);
    const unavailable = get(providerUnavailable$);
    const restored = await get(recording$);
    return {
      status: active ? "recording" : restored ? "recorded" : "idle",
      recording: restored,
      message:
        unavailable && unavailable.recordingId === restored?.id
          ? unavailable.message
          : undefined,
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
    beginDelivery$: command(({ set }) => {
      set(providerUnavailable$, null);
    }),
    reportUnavailable$: command(
      ({ set }, recordingId: string, message: string) => {
        set(providerUnavailable$, { recordingId, message });
      },
    ),
  };
}

type VoiceDraftData = ReturnType<typeof createVoiceDraftData>;
type VoiceDraftCommand = Command<Promise<void>, [AbortSignal]>;
type DeliverVoiceDraftCommand = Command<
  Promise<string | undefined>,
  [ComposerVoiceDeliveryMode, AbortSignal]
>;

function createVoiceDraftDelivery(
  data: VoiceDraftData,
  deliverText$: DeliverVoiceInputCommand,
  deliverClip$: DeliverVoiceInputCommand,
  readEditorContext$: Command<VoiceIoEditorContext, []>,
) {
  const { recording$, storageKey$ } = data;
  const transcription = createVoiceDraftTranscriptionSignals({
    storageKey$,
    readContext$: command(({ set }) => {
      return { editorContext: set(readEditorContext$) };
    }),
  });
  const deliver$ = command(
    async (
      { get, set },
      mode: ComposerVoiceDeliveryMode,
      signal: AbortSignal,
    ) => {
      set(data.beginDelivery$);
      const recording = await get(recording$);
      signal.throwIfAborted();
      if (!recording) {
        return;
      }
      const key = await get(storageKey$);
      signal.throwIfAborted();
      let clipId: string | undefined;
      if (mode === "voice") {
        await set(transcription.cancel$, signal);
        signal.throwIfAborted();
        const upload = get(data.currentUpload$);
        if (upload?.recordingId === recording.id) {
          clipId = await upload.finish(recording.sampleCount, signal);
          signal.throwIfAborted();
        }
        // Restored drafts and browsers without an Opus encoder own only PCM.
        if (!clipId) {
          const blob = await readVoiceDraftAudio(key, recording.id);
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
          clipId = uploaded.id;
        }
        await set(deliverClip$, clipId, signal);
      } else {
        if (get(composerVoiceOnly$)) {
          return;
        }
        set(data.discardUpload$, recording.id, signal);
        if (recording.asVoiceMessage) {
          const quota = await get(audioInputQuota$);
          signal.throwIfAborted();
          if (get(composerVoiceOnly$)) {
            return;
          }
          if (!quota.allowed) {
            await set(openAudioInputQuotaRecovery$, signal);
            return;
          }
        }
        const result = await set(transcription.transcribe$, signal);
        signal.throwIfAborted();
        if (result === undefined || get(composerVoiceOnly$)) {
          return;
        }
        if (result.kind === "unavailable") {
          set(data.reportUnavailable$, recording.id, result.message);
          return;
        }
        const text = result.text;
        if (text === undefined) {
          return;
        }
        if (text.trim()) {
          await set(deliverText$, text, signal);
        } else {
          toast.info(
            i18n.t(($) => {
              return $.chat.voice.noSpeechDetected;
            }),
          );
        }
      }

      signal.throwIfAborted();
      // Once the editor accepts this recording, a failed cleanup must not duplicate it.
      set(data.releaseRecording$, key);
      // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
      const removed = await settle(
        deleteVoiceDraftRecording(key, recording.id),
        signal,
      );
      signal.throwIfAborted();
      if (!removed.ok) {
        L.error("Voice recording cleanup failed", removed.error);
        toast.error(
          i18n.t(($) => {
            return $.chat.voice.cleanupFailed;
          }),
        );
      }
      return clipId;
    },
  );
  return {
    deliver$,
    cancel$: transcription.cancel$,
  };
}

function createVoiceDraftMutations(
  data: VoiceDraftData,
  deliver$: DeliverVoiceDraftCommand,
  cancelTranscription$: VoiceDraftCommand,
) {
  const { currentRecording$, storageKey$, capture } = data;
  const discard$ = command(async ({ get, set }, signal: AbortSignal) => {
    // Discarding mid-recording stops the microphone first, so no later chunk
    // is appended to the recording being removed. That recording may not
    // have stored its first chunk yet, and it is removed all the same.
    set(capture.cancel$);
    await set(cancelTranscription$, signal);
    signal.throwIfAborted();
    const recording = await get(currentRecording$);
    signal.throwIfAborted();
    if (!recording) {
      return;
    }
    const key = await get(storageKey$);
    signal.throwIfAborted();
    set(data.discardUpload$, recording.id, signal);
    await withRecordingFailureToast(
      deleteVoiceDraftRecording(key, recording.id),
      i18n.t(($) => {
        return $.chat.voice.discardRecordingFailed;
      }),
      signal,
    );
    signal.throwIfAborted();
    set(data.releaseRecording$, key);
  });
  const start$ = command(async ({ get, set }, signal: AbortSignal) => {
    const key = await get(storageKey$);
    signal.throwIfAborted();
    const id = crypto.randomUUID();
    const recording = await withRecordingFailureToast(
      createVoiceDraftRecording(key, id),
      i18n.t(($) => {
        return $.chat.voice.createRecordingFailed;
      }),
      signal,
    );
    signal.throwIfAborted();
    set(data.adoptRecording$, key, recording);
    if (recording.id !== id) {
      return;
    }
    const upload = await set(data.startUpload$, id, signal);
    signal.throwIfAborted();
    await withRecordingFailureToast(
      set(
        capture.start$,
        {
          append: async (samples, sequence) => {
            const appended = await appendVoiceDraftSamples(
              key,
              id,
              sequence,
              samples,
            );
            set(data.samplesAppended$, key, id, appended);
            upload?.push(samples, appended.sampleCount);
            signal.throwIfAborted();
            if (appended.sampleCount >= MAX_VOICE_MESSAGE_SAMPLES) {
              set(capture.cancel$);
            }
          },
        },
        signal,
      ),
      i18n.t(($) => {
        return $.chat.voice.startRecordingFailed;
      }),
      signal,
    );
    signal.throwIfAborted();
  });
  const finish$ = command(
    async ({ set }, mode: ComposerVoiceDeliveryMode, signal: AbortSignal) => {
      await withRecordingFailureToast(
        set(capture.finish$, signal),
        i18n.t(($) => {
          return $.chat.voice.finishRecordingFailed;
        }),
        signal,
      );
      signal.throwIfAborted();
      return await set(deliver$, mode, signal);
    },
  );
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

function createVoiceActionBindings(
  data: VoiceDraftData,
  mutations: ReturnType<typeof createVoiceDraftMutations>,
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
  // The recorded tray needs the last action to explain a failed transcription.
  // Only a live invocation should keep Desktop from refreshing.
  const invocation$ = state<{
    readonly action: ComposerVoicePendingAction;
    readonly active: boolean;
  } | null>(null);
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
        if (visible) {
          return;
        }
        const invocation = get(invocation$);
        if (get(capture.capture$)) {
          // Flush only to the draft. Sending or transcribing requires a click.
          get(data.currentUpload$)?.stopStaging();
          await set(capture.finish$, signal);
        } else if (invocation?.active && invocation.action === "starting") {
          // Cover both draft setup and a permission prompt that outlives the window.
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
      const owner = get(owner$);
      if (!owner || !get(audioInputAvailable$)) {
        return;
      }
      const signal = AbortSignal.any([owner.signal, parentSignal]);
      signal.throwIfAborted();
      // A stale Transcribe click must never authorize uploading audio.
      const voiceOnly = get(composerVoiceOnly$);
      if (action === "finish-text" && voiceOnly) {
        return;
      }
      const stopCapture = action === "toggle" && get(capture.capture$) !== null;
      const pending: ComposerVoicePendingAction =
        action === "discard"
          ? "discarding"
          : action === "finish-voice" || (stopCapture && voiceOnly)
            ? "uploading"
            : action === "finish-text" || stopCapture
              ? "transcribing"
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
            : set(finish$, pending === "uploading" ? "voice" : "text", signal);
      const clipId = await operation.finally(() => {
        if (get(invocation$) === invocation) {
          set(invocation$, { action: pending, active: false });
        }
      });
      signal.throwIfAborted();
      return clipId ?? undefined;
    },
  );
  const root$ = state<{ readonly element: HTMLElement } | null>(null);
  const setRootRef$ = onRef(
    command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
      const root = { element };
      set(root$, root);
      signal.addEventListener(
        "abort",
        () => {
          if (get(root$) === root) {
            set(root$, null);
          }
        },
        { once: true },
      );
    }),
  );
  // The global shortcut activates the same enabled control as a click, so it
  // shares the command's loadable state and cannot bypass disabled UI.
  const toggle$ = command(({ get }) => {
    get(root$)
      ?.element.querySelector<HTMLButtonElement>("[data-composer-voice-toggle]")
      ?.click();
  });
  return {
    owner$,
    invocation$: computed((get) => {
      return get(invocation$);
    }),
    setup$,
    run$,
    setRootRef$,
    toggle$,
  };
}

export function createComposerVoiceInputSignals(
  deliverText$: DeliverVoiceInputCommand,
  deliverClip$: DeliverVoiceInputCommand,
  readEditorContext$: Command<VoiceIoEditorContext, []>,
  draftTarget: string,
) {
  const data = createVoiceDraftData(draftTarget);
  const delivery = createVoiceDraftDelivery(
    data,
    deliverText$,
    deliverClip$,
    readEditorContext$,
  );
  const actions = createVoiceActionBindings(
    data,
    createVoiceDraftMutations(data, delivery.deliver$, delivery.cancel$),
  );
  return {
    // A mounted footer retains async read snapshots only within this owner.
    key: crypto.randomUUID(),
    ...actions,
    state$: data.state$,
    capture$: data.capture.capture$,
    captureStarting$: data.capture.starting$,
    voiceLevelSamples$: data.capture.voiceLevelSamples$,
  };
}
