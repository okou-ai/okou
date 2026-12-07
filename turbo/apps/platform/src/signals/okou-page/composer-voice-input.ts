import { command, computed, state, type Command } from "ccstate";
import type { VoiceIoEditorContext } from "@okouai/api-contracts/contracts/voice-io-transcribe";
import { toast } from "@okouai/ui/components/ui/sonner";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { uploadFileToStorage$ } from "./chat-draft.ts";
import { i18n } from "../../i18n/index.ts";
import { authenticatedIdentity$ } from "../auth.ts";
import { logger } from "../log.ts";
import { onRef, resetSignal, settle } from "../utils.ts";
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

export const composerVoiceMessagesEnabled$ = computed(async (get) => {
  const switches = await get(featureSwitches$);
  return switches[FeatureSwitchKey.ComposerVoiceMessages];
});

const composerVoiceQuota$ = computed(async (get) => {
  return (await get(composerVoiceMessagesEnabled$))
    ? null
    : await get(audioInputQuota$);
});

const L = logger("Composer:VoiceDraft");
export type ComposerVoiceInputStatus =
  "idle" | "recording" | "transcribing" | "recorded" | "failed" | "discarding";
export type ComposerVoiceDeliveryMode = "text" | "voice";
export type ComposerVoicePendingAction =
  "starting" | "transcribing" | "uploading" | "discarding";
type ComposerVoiceAction =
  "toggle" | "finish" | "finish-text" | "finish-voice" | "discard";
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
  const storageKey$ = computed(async (get): Promise<string> => {
    const identity = await get(authenticatedIdentity$);
    return JSON.stringify([identity.userId, identity.orgId, draftTarget]);
  });
  const storedRecording$ = computed(
    async (get): Promise<VoiceDraftRecordingRecord | null> => {
      const key = await get(storageKey$);
      return await readVoiceDraftRecording(key);
    },
  );
  const ownedRecording$ = state<OwnedVoiceDraftRecording | null>(null);
  // Mutations record their own outcome, so the recording never waits for a
  // second storage read after this composer has changed it. This includes a
  // recording whose first audio is still being stored.
  const currentRecording$ = computed(
    async (get): Promise<VoiceDraftRecordingRecord | null> => {
      const owned = get(ownedRecording$);
      const key = await get(storageKey$);
      return owned?.key === key ? owned.recording : await get(storedRecording$);
    },
  );
  const recording$ = computed(
    async (get): Promise<VoiceDraftRecordingRecord | null> => {
      const recording = await get(currentRecording$);
      return recording?.sampleCount ? recording : null;
    },
  );
  const capture = createVoiceDraftCaptureSignals();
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
    ownedRecording$,
    currentRecording$,
    recording$,
    capture,
    providerUnavailable$,
    state$,
  };
}

type VoiceDraftData = ReturnType<typeof createVoiceDraftData>;
type VoiceDraftCommand = Command<Promise<void>, [AbortSignal]>;
type DeliverVoiceDraftCommand = Command<
  Promise<void>,
  [ComposerVoiceDeliveryMode, AbortSignal]
>;

function createVoiceDraftDelivery(
  data: VoiceDraftData,
  deliverText$: DeliverVoiceInputCommand,
  deliverClip$: DeliverVoiceInputCommand,
  readEditorContext$: Command<VoiceIoEditorContext, []>,
) {
  const { recording$, storageKey$, ownedRecording$, providerUnavailable$ } =
    data;
  const incremental = createVoiceDraftTranscriptionSignals({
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
      set(providerUnavailable$, null);
      const recording = await get(recording$);
      signal.throwIfAborted();
      if (!recording) {
        return;
      }
      const key = await get(storageKey$);
      signal.throwIfAborted();
      if (mode === "voice") {
        await set(incremental.cancel$, signal);
        signal.throwIfAborted();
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
        await set(deliverClip$, uploaded.id, signal);
      } else {
        if (recording.asVoiceMessage) {
          const quota = await get(audioInputQuota$);
          signal.throwIfAborted();
          if (!quota.allowed) {
            await set(openAudioInputQuotaRecovery$, signal);
            return;
          }
        }
        const result = await set(incremental.transcribe$, signal);
        signal.throwIfAborted();
        if (result === undefined) {
          return;
        }
        if (result.kind === "unavailable") {
          set(providerUnavailable$, {
            recordingId: recording.id,
            message: result.message,
          });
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
      set(ownedRecording$, { key, recording: null });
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
    },
  );
  return {
    deliver$,
    initialize$: incremental.initialize$,
    append$: incremental.append$,
    cancel$: incremental.cancel$,
  };
}

function createVoiceDraftMutations(
  data: VoiceDraftData,
  deliver$: DeliverVoiceDraftCommand,
  initializeTranscription$: VoiceDraftCommand,
  appendTranscription$: Command<Promise<void>, [boolean, AbortSignal]>,
  cancelTranscription$: VoiceDraftCommand,
) {
  const { currentRecording$, storageKey$, ownedRecording$, capture } = data;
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
    await withRecordingFailureToast(
      deleteVoiceDraftRecording(key, recording.id),
      i18n.t(($) => {
        return $.chat.voice.discardRecordingFailed;
      }),
      signal,
    );
    signal.throwIfAborted();
    set(ownedRecording$, { key, recording: null });
  });
  const start$ = command(async ({ get, set }, signal: AbortSignal) => {
    const quota = await get(composerVoiceQuota$);
    signal.throwIfAborted();
    if (quota && !quota.allowed) {
      await set(openAudioInputQuotaRecovery$, signal);
      return;
    }
    const key = await get(storageKey$);
    signal.throwIfAborted();
    const id = crypto.randomUUID();
    const recording = await withRecordingFailureToast(
      createVoiceDraftRecording(key, id, quota === null),
      i18n.t(($) => {
        return $.chat.voice.createRecordingFailed;
      }),
      signal,
    );
    signal.throwIfAborted();
    set(ownedRecording$, { key, recording });
    if (recording.id !== id) {
      return;
    }
    if (!recording.asVoiceMessage) {
      await set(initializeTranscription$, signal);
    }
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
            set(ownedRecording$, (owned) => {
              return owned?.recording?.id === id
                ? { key, recording: appended }
                : owned;
            });
            signal.throwIfAborted();
            if (
              recording.asVoiceMessage &&
              appended.sampleCount >= MAX_VOICE_MESSAGE_SAMPLES
            ) {
              set(capture.cancel$);
            } else if (!recording.asVoiceMessage) {
              await set(appendTranscription$, false, signal);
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
      await set(deliver$, mode, signal);
    },
  );
  return { start$, finish$, discard$ };
}

function createVoiceActionBindings(
  data: VoiceDraftData,
  mutations: ReturnType<typeof createVoiceDraftMutations>,
) {
  const { capture } = data;
  const { start$, finish$, discard$ } = mutations;
  const internalOwner$ = state<ComposerVoiceInputOwner | null>(null);
  const resetOwner$ = resetSignal();
  const owner$ = computed((get) => {
    return get(internalOwner$);
  });
  const pendingAction$ = state<ComposerVoicePendingAction | null>(null);
  // The page or forward-target command owns cancellation, independently of
  // whether React currently mounts this composer's controls.
  const setup$ = command(({ get, set }, parentSignal: AbortSignal) => {
    parentSignal.throwIfAborted();
    const signal = set(resetOwner$, parentSignal);
    const owner = { signal };
    set(internalOwner$, owner);
    signal.addEventListener(
      "abort",
      () => {
        if (get(internalOwner$) === owner) {
          set(capture.cancel$);
          set(internalOwner$, null);
          set(pendingAction$, null);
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
      const pending: ComposerVoicePendingAction =
        action === "discard"
          ? "discarding"
          : action === "finish-voice"
            ? "uploading"
            : action === "finish" ||
                action === "finish-text" ||
                get(capture.capture$)
              ? "transcribing"
              : "starting";
      set(pendingAction$, pending);
      if (action === "discard") {
        await set(discard$, signal);
      } else if (action === "finish-voice") {
        await set(finish$, "voice", signal);
      } else if (
        action === "finish" ||
        action === "finish-text" ||
        get(capture.capture$)
      ) {
        await set(finish$, "text", signal);
      } else {
        await set(start$, signal);
      }
      signal.throwIfAborted();
      if (get(pendingAction$) === pending) {
        set(pendingAction$, null);
      }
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
  return { owner$, pendingAction$, setup$, run$, setRootRef$, toggle$ };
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
    createVoiceDraftMutations(
      data,
      delivery.deliver$,
      delivery.initialize$,
      delivery.append$,
      delivery.cancel$,
    ),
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
