import { command, computed, state, type State } from "ccstate";
import { now } from "../../lib/time.ts";
import {
  detach,
  Reason,
  resetSignal,
  settle,
  withCleanup,
  waitForBrowserPaint,
} from "../utils.ts";
import {
  openMedia,
  startAudioActivityMonitor,
  stopAudioActivityMonitorAndWait,
} from "./voice-io-stt.ts";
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

interface VoiceDraftCapture {
  readonly pcm: Awaited<ReturnType<typeof startVoiceDraftPcmCapture>>;
  readonly monitor: Awaited<ReturnType<typeof startAudioActivityMonitor>>;
  readonly startedAt: number;
}

interface VoiceDraftAcquisition {
  readonly signal: AbortSignal;
  readonly capture: VoiceDraftCapture | null;
  /** The capture was handed to finish; it is stopping, not starting. */
  readonly finishing?: true;
}

function createCaptureCompletionCommand(
  acquisition$: State<VoiceDraftAcquisition | null>,
  resetAcquisition$: ReturnType<typeof resetSignal>,
) {
  return command(
    ({ get, set }, pcm: VoiceDraftCapture["pcm"], signal: AbortSignal) => {
      // eslint-disable-next-line ccstate/no-with-cleanup -- Legacy 20261022: existing withCleanup only; do not add new usages.
      return withCleanup(pcm.completed, () => {
        if (get(acquisition$)?.signal === signal) {
          set(resetAcquisition$);
        }
      });
    },
  );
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
  const reads = createAcquisitionReads(acquisition$);
  const voiceLevelSamples$ = computed((get) => {
    return get(samples$);
  });

  const cancel$ = command(({ set }) => {
    set(resetAcquisition$);
    set(acquisition$, null);
  });

  const ownCapture$ = createCaptureCompletionCommand(
    acquisition$,
    resetAcquisition$,
  );

  const start$ = command(
    async (
      { get, set },
      persistence: VoiceDraftPcmPersistence,
      parentSignal: AbortSignal,
    ): Promise<boolean> => {
      parentSignal.throwIfAborted();
      if (get(acquisition$)) {
        return false;
      }
      const signal = set(resetAcquisition$, parentSignal);
      set(acquisition$, { signal, capture: null });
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
      // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
      const started = await settle(
        (async () => {
          await waitForBrowserPaint(signal);
          signal.throwIfAborted();
          const stream = await openMedia(signal);
          signal.throwIfAborted();
          if (!stream) {
            return null;
          }
          const pcm = await startVoiceDraftPcmCapture(
            stream,
            persistence,
            signal,
          );
          signal.throwIfAborted();
          detach(
            set(ownCapture$, pcm, signal),
            Reason.Daemon,
            "voice draft recording",
          );
          const startedAt = now();
          // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
          const monitored = await settle(
            startAudioActivityMonitor(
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
            ),
            signal,
          );
          signal.throwIfAborted();
          return {
            pcm,
            monitor: monitored.ok ? monitored.value : null,
            startedAt,
          };
        })(),
        signal,
      );
      if (!started.ok || !started.value) {
        if (get(acquisition$)?.signal === signal) {
          set(resetAcquisition$);
        }
        parentSignal.throwIfAborted();
        if (!started.ok) {
          throw started.error;
        }
        return false;
      }
      signal.throwIfAborted();
      set(acquisition$, { signal, capture: started.value });
      return true;
    },
  );

  const finish$ = command(async ({ get, set }, signal: AbortSignal) => {
    const acquisition = get(acquisition$);
    if (!acquisition?.capture) {
      return false;
    }
    const capture = acquisition.capture;
    // Taking the resource makes repeated Stop events harmless, without another
    // boolean or Promise atom mirroring the command's execution.
    set(acquisition$, { ...acquisition, capture: null, finishing: true });
    // eslint-disable-next-line ccstate/no-with-cleanup -- Legacy 20261022: existing withCleanup only; do not add new usages.
    await withCleanup(
      (async () => {
        if (capture.monitor) {
          await stopAudioActivityMonitorAndWait(capture.monitor);
          signal.throwIfAborted();
        }
        await capture.pcm.finish(signal);
        signal.throwIfAborted();
      })(),
      () => {
        if (get(acquisition$)?.signal === acquisition.signal) {
          set(resetAcquisition$);
        }
      },
    );
    signal.throwIfAborted();
    return true;
  });

  return { ...reads, voiceLevelSamples$, start$, finish$, cancel$ };
}
