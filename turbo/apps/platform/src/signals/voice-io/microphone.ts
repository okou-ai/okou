import { now as currentTimeMs } from "../../lib/time.ts";
import { computed } from "ccstate";
import { bestEffort, onDomEventFn } from "../utils.ts";
import { resolveAudioConfig } from "../../lib/voice-io/audio-config.ts";

const VOICE_LEVEL_SAMPLE_INTERVAL_MS = 100;
const MICROPHONE_PERMISSION = "microphone";

export const audioInputAvailable$ = computed(() => {
  const hasMic =
    typeof navigator !== "undefined" && !!navigator.mediaDevices?.getUserMedia;
  return hasMic;
});

function stopAllTracks(stream: MediaStream) {
  for (const track of stream.getTracks()) {
    track.stop();
  }
}

const VOICE_ACTIVITY_RMS_THRESHOLD = 0.025;

interface AudioActivityMonitor {
  readonly audioContext: AudioContext;
  readonly source: MediaStreamAudioSourceNode;
  readonly analyser: AnalyserNode;
  readonly samples: Float32Array<ArrayBuffer>;
  readonly cancelFrame: (handle: number) => void;
  frameId: number | null;
  stopped: boolean;
  closePromise: Promise<void> | null;
}

function audioActivityNow(): number {
  return typeof performance !== "undefined"
    ? performance.now()
    : currentTimeMs();
}

function rms(samples: Float32Array<ArrayBufferLike>): number {
  let sum = 0;
  for (const sample of samples) {
    sum += sample * sample;
  }
  return Math.sqrt(sum / samples.length);
}

// Loudness at which a level sample reaches the waveform's full height.
const VOICE_LEVEL_FULL_SCALE_RMS = 0.12;

/** A continuous 0-1 level, so neighbouring waveform bars do not step. */
function voiceActivityLevel(value: number): number {
  if (value < VOICE_ACTIVITY_RMS_THRESHOLD) {
    return 0;
  }
  return Math.min(1, value / VOICE_LEVEL_FULL_SCALE_RMS);
}

async function closeAudioContextQuietly(
  audioContext: AudioContext,
): Promise<void> {
  // eslint-disable-next-line ccstate/no-best-effort -- Legacy 20261029: existing bestEffort only; do not add new usages.
  await bestEffort(audioContext.close());
}

export async function startAudioActivityMonitor(
  stream: MediaStream,
  onLevelSample: (level: number) => void,
  signal: AbortSignal,
): Promise<AudioActivityMonitor> {
  signal.throwIfAborted();
  const audioContext = new AudioContext();
  let monitor: AudioActivityMonitor | null = null;
  signal.addEventListener(
    "abort",
    onDomEventFn(() => {
      if (monitor) {
        stopAudioActivityMonitor(monitor);
        return;
      }
      return closeAudioContextQuietly(audioContext);
    }),
    { once: true },
  );
  await audioContext.resume();
  signal.throwIfAborted();

  const source = audioContext.createMediaStreamSource(stream);
  const analyser = audioContext.createAnalyser();
  const requestFrame = window.requestAnimationFrame.bind(window);
  analyser.fftSize = 1024;
  source.connect(analyser);

  const startedMonitor: AudioActivityMonitor = {
    audioContext,
    source,
    analyser,
    samples: new Float32Array(analyser.fftSize),
    cancelFrame: window.cancelAnimationFrame.bind(window),
    frameId: null,
    stopped: false,
    closePromise: null,
  };
  monitor = startedMonitor;

  let nextLevelSampleAt = audioActivityNow() + VOICE_LEVEL_SAMPLE_INTERVAL_MS;
  const update = () => {
    if (startedMonitor.stopped) {
      return;
    }
    startedMonitor.analyser.getFloatTimeDomainData(startedMonitor.samples);
    const level = voiceActivityLevel(rms(startedMonitor.samples));
    const currentTime = audioActivityNow();
    if (currentTime >= nextLevelSampleAt) {
      onLevelSample(level);
      nextLevelSampleAt = currentTime + VOICE_LEVEL_SAMPLE_INTERVAL_MS;
    }
    startedMonitor.frameId = requestFrame(update);
  };

  update();
  return startedMonitor;
}

function stopAudioActivityMonitor(monitor: AudioActivityMonitor): void {
  if (monitor.stopped) {
    return;
  }

  monitor.stopped = true;
  if (monitor.frameId !== null) {
    monitor.cancelFrame(monitor.frameId);
    monitor.frameId = null;
  }
  monitor.source.disconnect();
  monitor.analyser.disconnect();
  monitor.closePromise = closeAudioContextQuietly(monitor.audioContext);
}

export async function stopAudioActivityMonitorAndWait(
  monitor: AudioActivityMonitor,
): Promise<void> {
  stopAudioActivityMonitor(monitor);
  if (monitor.closePromise) {
    await monitor.closePromise;
  }
}

export async function openMedia(signal: AbortSignal) {
  const audioConfig = await resolveAudioConfig();
  signal.throwIfAborted();
  // A site with microphone access already granted can still be blocked by
  // the system. Not all browsers support querying the microphone permission.
  const [permission, request] = await Promise.allSettled([
    navigator.permissions?.query({ name: MICROPHONE_PERMISSION }),
    requestMicrophone(audioConfig.constraints, signal),
  ]);
  signal.throwIfAborted();
  if (request.status === "fulfilled") {
    return request.value;
  }
  const error: unknown = request.reason;
  const state =
    permission.status === "fulfilled" ? permission.value?.state : undefined;
  const policy = (document as DocumentWithFeaturePolicy).featurePolicy;
  if (
    error instanceof DOMException &&
    error.name === "NotAllowedError" &&
    state !== "granted" &&
    policy?.allowsFeature(MICROPHONE_PERMISSION) !== false
  ) {
    return null;
  }
  throw error;
}

interface DocumentWithFeaturePolicy extends Document {
  readonly featurePolicy?: { allowsFeature(name: string): boolean };
}

async function requestMicrophone(
  constraints: MediaTrackConstraints,
  signal: AbortSignal,
) {
  // getUserMedia cannot be cancelled. Release a late stream before propagating
  // cancellation, and own every acquired track before recorder setup can fail.
  const stream = await navigator.mediaDevices.getUserMedia({
    audio: constraints,
  });
  if (signal.aborted) {
    stopAllTracks(stream);
    signal.throwIfAborted();
  }
  signal.addEventListener(
    "abort",
    () => {
      stopAllTracks(stream);
    },
    { once: true },
  );
  return stream;
}
