import { now as currentTimeMs } from "../../lib/time.ts";
import { computed } from "ccstate";
import { logger } from "../log.ts";
import { bestEffort, onDomEventFn, settle } from "../utils.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import { resolveAudioConfig } from "../../lib/voice-io/audio-config.ts";
import { i18n } from "../../i18n/index.ts";

const L = logger("VoiceIO:Capture");
const VOICE_LEVEL_SAMPLE_INTERVAL_MS = 100;

export const audioInputAvailable$ = computed(() => {
  const hasMic =
    typeof navigator !== "undefined" && !!navigator.mediaDevices?.getUserMedia;
  return hasMic;
});

function stopAllTracks(stream: MediaStream | null) {
  if (stream) {
    for (const track of stream.getTracks()) {
      track.stop();
    }
  }
}

const VOICE_ACTIVITY_RMS_THRESHOLD = 0.025;

function microphoneAccessDeniedMessage(): string {
  return i18n.t(($) => {
    return $.chat.voice.microphoneAccessDenied;
  });
}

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
): Promise<AudioActivityMonitor | null> {
  const AudioContextConstructor = audioContextConstructor();
  if (!AudioContextConstructor) {
    return null;
  }

  signal.throwIfAborted();
  const audioContext = new AudioContextConstructor();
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
  if (
    typeof audioContext.createMediaStreamSource !== "function" ||
    typeof audioContext.createAnalyser !== "function"
  ) {
    return null;
  }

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

interface WindowWithWebkitAudioContext extends Window {
  readonly webkitAudioContext?: typeof AudioContext;
}

function audioContextConstructor(): typeof AudioContext | undefined {
  if (typeof window === "undefined") {
    return undefined;
  }
  return (
    window.AudioContext ??
    (window as WindowWithWebkitAudioContext).webkitAudioContext
  );
}

export async function openMedia(signal: AbortSignal) {
  const audioConfig = await resolveAudioConfig();
  signal.throwIfAborted();
  // getUserMedia cannot be cancelled. Release a late stream before propagating
  // cancellation, and own every acquired track before recorder setup can fail.
  // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
  const opened = await settle(
    navigator.mediaDevices.getUserMedia({ audio: audioConfig.constraints }),
  );
  if (!opened.ok) {
    signal.throwIfAborted();
    L.error("Microphone access denied", opened.error);
    toast.error(microphoneAccessDeniedMessage());
    return;
  }
  if (signal.aborted) {
    stopAllTracks(opened.value);
    signal.throwIfAborted();
  }
  signal.addEventListener(
    "abort",
    () => {
      stopAllTracks(opened.value);
    },
    { once: true },
  );
  return opened.value;
}
