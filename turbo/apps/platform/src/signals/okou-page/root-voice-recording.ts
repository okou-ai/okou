import { command, computed, state, type Command } from "ccstate";
import { isNetworkRequestError } from "../../lib/network-error.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import {
  authenticatedIdentity$,
  authenticatedSessionKey$,
  currentWorkspaceIdentity$,
} from "../auth.ts";
import { rootRecordingEnabled$ } from "../external/feature-switch.ts";
import {
  appendVoiceDraftSamples,
  createVoiceDraftRecording,
  deleteVoiceDraftRecording,
  MAX_WAV_SAMPLES,
  readVoiceDraftAudio,
  readVoiceDraftRecording,
  type VoiceDraftRecordingRecord,
} from "../external/voice-draft-store.ts";
import { resetSignal } from "../utils.ts";
import { audioInputAvailable$ } from "../voice-io/microphone.ts";
import {
  createVoiceDraftCaptureSignals,
  type VoiceLevelSample,
} from "../voice-io/voice-draft-capture.ts";
import { VOICE_DRAFT_PCM_SAMPLE_RATE } from "../voice-io/voice-draft-pcm.ts";
import {
  MAX_STREAM_SAMPLES,
  startVoiceUpload,
} from "../voice-io/voice-upload.ts";
import { uploadFileToStorage$ } from "./chat-draft.ts";

const ROOT_VOICE_DRAFT_TARGET = "root";

export type RootVoicePendingAction = "starting" | "uploading" | "discarding";

export interface RootVoiceState {
  readonly status: "idle" | "recording" | "recorded";
  readonly recording: VoiceDraftRecordingRecord | null;
}

export interface RootVoiceComposerHandle {
  readonly key: string;
  readonly draftTarget: string;
  readonly threadId: string | undefined;
  readonly element: HTMLElement;
}

export interface RootVoicePendingSend {
  readonly draftTarget: string;
  readonly durationMs: number;
  readonly samples: readonly VoiceLevelSample[];
}

interface OwnedVoiceDraftRecording {
  readonly key: string;
  readonly recording: VoiceDraftRecordingRecord | null;
}

export interface LastVisitedVoiceTarget {
  readonly draftTarget: string;
  readonly threadId: string | undefined;
}

type DeliverVoiceInputCommand = Command<
  Promise<void>,
  [readonly string[], AbortSignal]
>;

function keyFor(identity: { userId: string; orgId: string }) {
  return JSON.stringify([
    identity.userId,
    identity.orgId,
    ROOT_VOICE_DRAFT_TARGET,
  ]);
}

const storageKey$ = computed(async (get): Promise<string> => {
  return keyFor(await get(authenticatedIdentity$));
});

const ownedRecording$ = state<OwnedVoiceDraftRecording | null>(null);
const upload$ = state<Awaited<ReturnType<typeof startVoiceUpload>>>(null);
const resetUpload$ = resetSignal();
const resetStart$ = resetSignal();
const capture = createVoiceDraftCaptureSignals();

const invocation$ = state<{
  readonly action: RootVoicePendingAction;
  readonly active: boolean;
} | null>(null);

const mountedComposers$ = state<ReadonlyMap<string, RootVoiceComposerHandle>>(
  new Map(),
);
const focusedComposer$ = state<RootVoiceComposerHandle | null>(null);
const lastVisitedTarget$ = state<LastVisitedVoiceTarget | null>(null);
const pendingFocusTarget$ = state<string | null>(null);
const pendingSends$ = state<ReadonlyMap<string, RootVoicePendingSend>>(
  new Map(),
);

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
      owned?.key === key ? owned.recording : await readVoiceDraftRecording(key);
    return get(authenticatedSessionKey$) === owner ? recording : null;
  },
);

const recording$ = computed(
  async (get): Promise<VoiceDraftRecordingRecord | null> => {
    const recording = await get(currentRecording$);
    return recording?.sampleCount ? recording : null;
  },
);

export const rootVoiceState$ = computed(
  async (get): Promise<RootVoiceState> => {
    const active = get(capture.capture$);
    if (active) {
      const restored = await get(recording$);
      return { status: "recording", recording: restored };
    }
    const currentInvocation = get(invocation$);
    if (currentInvocation?.active && currentInvocation.action === "uploading") {
      return { status: "idle", recording: null };
    }
    const restored = await get(recording$);
    return {
      status: restored ? "recorded" : "idle",
      recording: restored,
    };
  },
);

export const rootVoiceCapture$ = capture.capture$;
export const rootVoiceCaptureStarting$ = capture.starting$;
export const rootVoiceLevelSamples$ = capture.voiceLevelSamples$;

export const rootVoiceSampleLimit$ = computed((get) => {
  return get(upload$) ? MAX_STREAM_SAMPLES : MAX_WAV_SAMPLES;
});

export const rootVoiceInvocation$ = computed((get) => {
  return get(invocation$);
});

export const rootVoiceFocusedComposer$ = computed((get) => {
  return get(focusedComposer$);
});

export const rootVoiceFocusedComposerKey$ = computed((get) => {
  return get(focusedComposer$)?.key ?? null;
});

export const rootVoiceMountedComposers$ = computed((get) => {
  return get(mountedComposers$);
});

export const rootVoiceLastVisitedTarget$ = computed((get) => {
  return get(lastVisitedTarget$);
});

export const setPendingRootVoiceFocusTarget$ = command(
  ({ set }, draftTarget: string | null) => {
    set(pendingFocusTarget$, draftTarget);
  },
);

export const rootVoicePendingSends$ = computed((get) => {
  return get(pendingSends$);
});

export const rootVoiceActive$ = computed((get) => {
  return get(capture.capture$) !== null || get(capture.starting$);
});

export const showRootVoiceFloatingBubble$ = computed((get) => {
  if (!get(rootRecordingEnabled$)) {
    return false;
  }
  if (!get(rootVoiceActive$)) {
    return false;
  }
  return get(focusedComposer$) === null;
});

const startUpload$ = command(
  async ({ get, set }, key: string, id: string, parentSignal: AbortSignal) => {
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

export const retireRootVoiceRecording$ = command(({ set }) => {
  set(capture.cancel$);
  set(resetStart$);
  set(resetUpload$);
  set(upload$, null);
  set(ownedRecording$, null);
  set(invocation$, null);
  set(focusedComposer$, null);
  set(lastVisitedTarget$, null);
  set(pendingFocusTarget$, null);
  set(pendingSends$, new Map());
});

export const setupRootVoiceRecording$ = command(
  ({ set }, rootSignal: AbortSignal) => {
    rootSignal.throwIfAborted();
    rootSignal.addEventListener(
      "abort",
      () => {
        set(retireRootVoiceRecording$);
      },
      { once: true },
    );
  },
);

export const focusRootVoiceComposer$ = command(
  ({ get, set }, handle: RootVoiceComposerHandle) => {
    if (get(focusedComposer$)?.key !== handle.key) {
      set(focusedComposer$, handle);
    }
    const last = get(lastVisitedTarget$);
    if (
      last?.draftTarget !== handle.draftTarget ||
      last?.threadId !== handle.threadId
    ) {
      set(lastVisitedTarget$, {
        draftTarget: handle.draftTarget,
        threadId: handle.threadId,
      });
    }
  },
);

export const blurRootVoiceComposer$ = command(({ get, set }, key: string) => {
  if (get(focusedComposer$)?.key === key) {
    set(focusedComposer$, null);
  }
});

export function focusComposerElement(element: HTMLElement): void {
  const editable = element.querySelector<HTMLElement>(
    '[contenteditable="true"], textarea',
  );
  if (editable) {
    editable.focus();
    return;
  }
  element.focus();
}

export const registerRootVoiceComposer$ = command(
  ({ get, set }, handle: RootVoiceComposerHandle) => {
    const next = new Map(get(mountedComposers$));
    next.set(handle.key, handle);
    set(mountedComposers$, next);

    const pendingTarget = get(pendingFocusTarget$);
    if (pendingTarget && pendingTarget === handle.draftTarget) {
      set(pendingFocusTarget$, null);
      set(focusRootVoiceComposer$, handle);
      focusComposerElement(handle.element);
      return;
    }

    const activeElement = handle.element.ownerDocument.activeElement;
    if (activeElement && handle.element.contains(activeElement)) {
      set(focusRootVoiceComposer$, handle);
    }
  },
);

export const unregisterRootVoiceComposer$ = command(
  ({ get, set }, key: string) => {
    const current = get(mountedComposers$);
    if (current.has(key)) {
      const next = new Map(current);
      next.delete(key);
      set(mountedComposers$, next);
    }
    if (get(focusedComposer$)?.key === key) {
      set(focusedComposer$, null);
    }
  },
);

export const startRootVoiceRecording$ = command(
  async (
    { get, set },
    rootSignal: AbortSignal,
  ): Promise<{ status: "permission-denied" } | undefined> => {
    rootSignal.throwIfAborted();
    if (!get(audioInputAvailable$)) {
      return;
    }
    const currentInvocation = get(invocation$);
    if (
      get(capture.capture$) !== null ||
      get(capture.starting$) ||
      currentInvocation?.active
    ) {
      return;
    }
    const invocation = { action: "starting" as const, active: true };
    set(invocation$, invocation);
    const run = async (): Promise<{ status: "permission-denied" } | void> => {
      const signal = set(resetStart$, rootSignal);
      const key = await get(storageKey$);
      signal.throwIfAborted();
      const id = crypto.randomUUID();
      const recording = await createVoiceDraftRecording(key, id);
      signal.throwIfAborted();
      set(ownedRecording$, { key, recording });
      if (recording.id !== id) {
        return;
      }
      const upload = await set(startUpload$, key, id, signal);
      const sampleLimit = upload ? MAX_STREAM_SAMPLES : MAX_WAV_SAMPLES;
      signal.throwIfAborted();
      using pendingUpload = {
        started: false,
        [Symbol.dispose]() {
          if (!this.started && !signal.aborted) {
            set(discardUpload$, id, signal);
          }
        },
      };
      const result = await set(
        capture.start$,
        {
          append: async (samples, sequence) => {
            const { recording: appended, batch } =
              await appendVoiceDraftSamples(
                key,
                id,
                sequence,
                samples,
                sampleLimit,
              );
            signal.throwIfAborted();
            set(ownedRecording$, (owned) => {
              return owned?.recording?.id === id
                ? { key, recording: appended }
                : owned;
            });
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
    };
    const result = await run().finally(() => {
      if (get(invocation$) === invocation) {
        set(invocation$, { action: "starting", active: false });
      }
    });
    rootSignal.throwIfAborted();
    return result ?? undefined;
  },
);

export const discardRootVoiceRecording$ = command(
  async ({ get, set }, rootSignal: AbortSignal) => {
    rootSignal.throwIfAborted();
    const invocation = { action: "discarding" as const, active: true };
    set(invocation$, invocation);
    const run = async () => {
      set(capture.cancel$);
      set(resetStart$);
      const recording = await get(currentRecording$);
      rootSignal.throwIfAborted();
      if (!recording) {
        return;
      }
      const key = await get(storageKey$);
      rootSignal.throwIfAborted();
      set(discardUpload$, recording.id, rootSignal);
      await deleteVoiceDraftRecording(key, recording.id);
      rootSignal.throwIfAborted();
      set(upload$, null);
      set(ownedRecording$, { key, recording: null });
    };
    await run().finally(() => {
      if (get(invocation$) === invocation) {
        set(invocation$, { action: "discarding", active: false });
      }
    });
    rootSignal.throwIfAborted();
  },
);

const deliverRootVoiceDraft$ = command(
  async (
    { get, set },
    deliverClips$: DeliverVoiceInputCommand,
    rootSignal: AbortSignal,
  ) => {
    const recording = await get(recording$);
    rootSignal.throwIfAborted();
    if (!recording) {
      return;
    }
    const key = await get(storageKey$);
    rootSignal.throwIfAborted();
    const upload = get(upload$);
    let clipIds =
      upload?.recordingId === recording.id
        ? await upload.finish(recording, rootSignal)
        : undefined;
    rootSignal.throwIfAborted();
    if (!clipIds && recording.sampleCount > MAX_WAV_SAMPLES) {
      const restored = await set(startUpload$, key, recording.id, rootSignal);
      rootSignal.throwIfAborted();
      clipIds = await restored?.finish(recording, rootSignal);
      rootSignal.throwIfAborted();
    }
    if (!clipIds) {
      const blob = await readVoiceDraftAudio(key, recording, rootSignal);
      rootSignal.throwIfAborted();
      const file = new File([blob], "Voice recording.wav", {
        type: blob.type,
      });
      const uploaded = await set(
        uploadFileToStorage$,
        file,
        undefined,
        true,
        rootSignal,
      );
      rootSignal.throwIfAborted();
      clipIds = [uploaded.id];
    }
    await set(deliverClips$, clipIds, rootSignal);
    rootSignal.throwIfAborted();
    if (get(upload$)?.recordingId === recording.id) {
      set(upload$, null);
    }
    if (get(ownedRecording$)?.recording?.id === recording.id) {
      set(ownedRecording$, { key, recording: null });
    }
    await deleteVoiceDraftRecording(key, recording.id);
    rootSignal.throwIfAborted();
    return clipIds;
  },
);

export const finishRootVoiceRecording$ = command(
  async (
    { get, set },
    deliverClips$: DeliverVoiceInputCommand,
    rootSignal: AbortSignal,
  ) => {
    rootSignal.throwIfAborted();
    const invocation = { action: "uploading" as const, active: true };
    set(invocation$, invocation);
    const run = async () => {
      const [captured, staged] = await Promise.allSettled([
        set(capture.finish$, rootSignal),
        get(upload$)?.takePending(),
      ]);
      rootSignal.throwIfAborted();
      if (captured.status === "rejected") {
        throw captured.reason;
      }
      if (
        staged.status === "rejected" &&
        !isNetworkRequestError(staged.reason)
      ) {
        throw staged.reason;
      }
      const clipIds = await set(
        deliverRootVoiceDraft$,
        deliverClips$,
        rootSignal,
      );
      return clipIds ? ({ status: "delivered", clipIds } as const) : undefined;
    };
    const result = await run().finally(() => {
      if (get(invocation$) === invocation) {
        set(invocation$, { action: "uploading", active: false });
      }
    });
    rootSignal.throwIfAborted();
    return result;
  },
);

export const beginPendingRootVoiceSend$ = command(
  ({ get, set }, draftTarget: string): RootVoicePendingSend | null => {
    if (get(pendingSends$).has(draftTarget)) {
      return null;
    }
    const activeCapture = get(capture.capture$);
    const owned = get(ownedRecording$);
    const durationMs = activeCapture
      ? Math.max(0, now() - activeCapture.startedAt)
      : ((owned?.recording?.sampleCount ?? 0) / VOICE_DRAFT_PCM_SAMPLE_RATE) *
        1000;
    const entry: RootVoicePendingSend = {
      draftTarget,
      durationMs,
      samples: get(capture.voiceLevelSamples$),
    };
    const next = new Map(get(pendingSends$));
    next.set(draftTarget, entry);
    set(pendingSends$, next);
    return entry;
  },
);

export const endPendingRootVoiceSend$ = command(
  ({ get, set }, entry: RootVoicePendingSend) => {
    const current = get(pendingSends$);
    if (current.get(entry.draftTarget) === entry) {
      const cleaned = new Map(current);
      cleaned.delete(entry.draftTarget);
      set(pendingSends$, cleaned);
    }
  },
);
