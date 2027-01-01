import { command, computed, state, type State } from "ccstate";
import { now } from "../../lib/time.ts";
import {
  detach,
  Reason,
  resetSignal,
  waitForBrowserPaint,
  withCleanup,
} from "../utils.ts";
import {
  openMedia,
  startAudioActivityMonitor,
  stopAudioActivityMonitorAndWait,
} from "./microphone.ts";
import {
  startVoiceDraftPcmCapture,
  type VoiceDraftPcmPersistence,
} from "./voice-draft-pcm.ts";

export interface VoiceLevelSample {
  readonly id: number;
  /** Loudness from 0 (silence) to 1 (full waveform height). */
  readonly level: number;
}

// Enough samples for the waveform to fill the widest recording tray, so the
// strip never starts partway across.
const VOICE_LEVEL_SAMPLE_COUNT = 120;
const INITIAL_VOICE_LEVEL_SAMPLES: readonly VoiceLevelSample[] = Array.from(
  { length: VOICE_LEVEL_SAMPLE_COUNT },
  (_, id) => {
    return { id, level: 0 };
  },
);

export interface VoiceDraftCapture {
  readonly pcm: Awaited<ReturnType<typeof startVoiceDraftPcmCapture>>;
  readonly monitor: Awaited<ReturnType<typeof startAudioActivityMonitor>>;
  readonly startedAt: number;
}

interface VoiceDraftAcquisition {
  readonly signal: AbortSignal;
  readonly capture: VoiceDraftCapture | null;
  /** The capture was handed to finish; it is stopping, not starting. */
  readonly finishing?: Promise<void>;
}

function createAcquisitionReads(
  acquisition$: State<VoiceDraftAcquisition | null>,
) {
  const capture$ = computed((get) => {
    return get(acquisition$)?.capture ?? null;
  });
  // The microphone is being opened: permission, device and audio graph.
  const starting$ = computed((get) => {
    const acquisition = get(acquisition$);
    return (
      acquisition !== null &&
      acquisition.capture === null &&
      !acquisition.finishing
    );
  });
  return { capture$, starting$ };
}

export function createVoiceDraftCaptureSignals() {
  const samples$ = state(INITIAL_VOICE_LEVEL_SAMPLES);
  const acquisition$ = state<VoiceDraftAcquisition | null>(null);
  const resetAcquisition$ = resetSignal();
  const resetMicrophone$ = resetSignal();
  const reads = createAcquisitionReads(acquisition$);
  const voiceLevelSamples$ = computed((get) => {
    return get(samples$);
  });

  const cancel$ = command(({ set }) => {
    set(resetAcquisition$);
    set(acquisition$, null);
  });

  const start$ = command(
    async (
      { get, set },
      persistence: VoiceDraftPcmPersistence,
      parentSignal: AbortSignal,
    ): Promise<{ status: "permission-denied" } | void> => {
      parentSignal.throwIfAborted();
      if (get(acquisition$)) {
        return;
      }
      const signal = set(resetAcquisition$, parentSignal);
      const opening = { signal, capture: null };
      set(acquisition$, opening);
      // Until capture takes ownership, any failed start must release the device.
      // A browser operation can throw AbortError without cancelling our signal.
      using _opening = {
        [Symbol.dispose]() {
          if (get(acquisition$) === opening) {
            set(resetAcquisition$);
          }
        },
      };
      set(samples$, INITIAL_VOICE_LEVEL_SAMPLES);
      signal.addEventListener(
        "abort",
        () => {
          if (get(acquisition$)?.signal === signal) {
            set(acquisition$, null);
          }
        },
        { once: true },
      );
      await waitForBrowserPaint(signal);
      signal.throwIfAborted();
      const stream = await openMedia(set(resetMicrophone$, signal));
      signal.throwIfAborted();
      if (!stream) {
        return { status: "permission-denied" };
      }
      const pcm = await startVoiceDraftPcmCapture(stream, persistence, signal);
      signal.throwIfAborted();
      // eslint-disable-next-line ccstate/no-with-cleanup -- 20261229: A failed PCM write must stop the microphone and prevent unbounded buffering.
      const completed = withCleanup(pcm.completed, () => {
        if (get(acquisition$)?.signal === signal) {
          set(resetAcquisition$);
        }
      });
      detach(completed, Reason.Daemon, "voice draft recording");
      const startedAt = now();
      const monitor = await startAudioActivityMonitor(
        stream,
        (level) => {
          set(samples$, (samples) => {
            return [
              ...samples.slice(1),
              { id: (samples.at(-1)?.id ?? 0) + 1, level },
            ];
          });
        },
        signal,
      );
      signal.throwIfAborted();
      set(acquisition$, { signal, capture: { pcm, monitor, startedAt } });
    },
  );

  const finish$ = command(async ({ get, set }, signal: AbortSignal) => {
    const acquisition = get(acquisition$);
    if (acquisition?.finishing) {
      // Send immediately after reopening must include the last buffered samples.
      await acquisition.finishing;
      signal.throwIfAborted();
      return false;
    }
    if (!acquisition?.capture) {
      return false;
    }
    const capture = acquisition.capture;
    // Release the device synchronously. The worklet can finish writing the
    // audio already captured without keeping the microphone open.
    set(resetMicrophone$);
    set(acquisition$, {
      ...acquisition,
      capture: null,
      finishing: capture.pcm.completed,
    });
    await stopAudioActivityMonitorAndWait(capture.monitor);
    signal.throwIfAborted();
    await capture.pcm.finish(signal);
    signal.throwIfAborted();
    return true;
  });

  return { ...reads, voiceLevelSamples$, start$, finish$, cancel$ };
}
