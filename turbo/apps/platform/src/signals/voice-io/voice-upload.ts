import { uploadsContract } from "@okouai/api-contracts/client/uploads";
import {
  MAX_TOTAL_AUDIO_BYTES,
  MAX_VOICE_CLIPS,
} from "@okouai/api-contracts/contracts/voice-clips";
import type { ApiClientFactory } from "../api-client.ts";
import {
  readVoiceDraftChunks,
  type VoiceDraftRecordingRecord,
} from "../external/voice-draft-store.ts";
import { createDeferredPromise, detach, Reason } from "../utils.ts";
import { accept } from "../../lib/accept.ts";
import { VOICE_DRAFT_PCM_SAMPLE_RATE } from "./voice-draft-pcm.ts";

const batchSize = 250; // Five seconds of 20 ms packets.
const packetsPerSecond = 50;
const opus = Object.freeze({
  codec: "opus",
  sampleRate: VOICE_DRAFT_PCM_SAMPLE_RATE,
  numberOfChannels: 1,
  bitrate: 32_000,
  bitrateMode: "constant",
  opus: { frameDuration: 1_000_000 / packetsPerSecond },
} satisfies AudioEncoderConfig);

// Each independent ten-minute clip fits the existing PATCH, Opus and R2
// limits. At 32 kbps CBR each packet is 80 bytes. Reserve two more bytes
// per packet for Ogg lacing and page headers, plus headers and a tail per clip.
const clipSamples = 600 * VOICE_DRAFT_PCM_SAMPLE_RATE;
const packetSamples = VOICE_DRAFT_PCM_SAMPLE_RATE / packetsPerSecond;
const packetBytes = opus.bitrate / 8 / packetsPerSecond + 2;
const clipOverheadBytes = 256;
export const MAX_STREAM_SAMPLES = Math.min(
  MAX_VOICE_CLIPS * clipSamples,
  Math.floor(
    (MAX_TOTAL_AUDIO_BYTES - MAX_VOICE_CLIPS * clipOverheadBytes) / packetBytes,
  ) * packetSamples,
);

function createClip(createClient: ApiClientFactory, signal: AbortSignal) {
  const recordingId = crypto.randomUUID();
  const client = createClient(uploadsContract);
  const packets: string[] = [];
  let offset = 0;
  let samples = 0;
  let started = false;
  let unavailable = false;
  let receipt: string | undefined;
  const encoder = new AudioEncoder({
    output(chunk) {
      const bytes = new Uint8Array(chunk.byteLength);
      chunk.copyTo(bytes);
      packets.push(btoa(String.fromCharCode(...bytes)));
    },
    error() {
      unavailable = true;
    },
  });
  encoder.configure(opus);
  function close() {
    signal.removeEventListener("abort", close);
    if (encoder.state !== "closed") {
      encoder.close();
    }
  }
  signal.addEventListener("abort", close, { once: true });

  async function append(owner: AbortSignal, final: boolean, sending: boolean) {
    owner.throwIfAborted();
    const batch = packets.slice(0, batchSize);
    started = true;
    const response = await accept(
      client.voice({
        body: {
          recordingId,
          offset,
          packets: batch,
          samples: final ? samples : undefined,
        },
        fetchOptions: { signal: owner },
      }),
      [200, 409, 503],
      owner,
      { showErrorToast: sending },
    );
    owner.throwIfAborted();
    if (response.status !== 200) {
      unavailable = true;
      return;
    }
    if (
      response.body.offset !== offset + batch.length ||
      (final && !response.body.fileId)
    ) {
      throw new Error("Incomplete voice upload");
    }
    offset = response.body.offset;
    packets.splice(0, batch.length);
    receipt = response.body.fileId;
  }

  return {
    get samples() {
      return samples;
    },
    get unavailable() {
      return unavailable;
    },
    encode(data: Float32Array<ArrayBuffer>) {
      const frame = new AudioData({
        format: "f32",
        sampleRate: opus.sampleRate,
        numberOfChannels: 1,
        numberOfFrames: data.length,
        timestamp: Math.round((samples * 1_000_000) / opus.sampleRate),
        data,
      });
      encoder.encode(frame);
      frame.close();
      samples += data.length;
    },
    async seal() {
      if (encoder.state !== "closed") {
        using _encoder = { [Symbol.dispose]: close };
        await encoder.flush();
      }
    },
    async stage(owner: AbortSignal, sending: boolean) {
      // A sealed clip retains its last packet until explicit Send. Only the
      // final PATCH can trim the encoder padding and publish a private file.
      const minimum = encoder.state === "closed" ? batchSize + 1 : batchSize;
      while (!unavailable && packets.length >= minimum) {
        await append(owner, false, sending);
      }
    },
    async finish(owner: AbortSignal) {
      if (!receipt && !unavailable) {
        await append(owner, true, true);
      }
      return receipt;
    },
    discard(owner: AbortSignal) {
      if (!started || receipt) {
        return;
      }
      // Local removal must not wait for R2. The page owns the cleanup request,
      // and the worker expires abandoned prefixes if it cannot be delivered.
      detach(
        accept(
          client.voice({
            body: { recordingId, offset, packets: [], discard: true },
            fetchOptions: { signal: owner },
          }),
          [200],
          owner,
          { showErrorToast: false },
        ),
        Reason.Daemon,
        "discard staged voice recording",
      );
    },
  };
}

// A single reader owns encoding and PATCH order. While it waits on the
// network, the microphone only advances a cursor in the durable PCM draft.
export async function startVoiceUpload(
  key: string,
  recordingId: string,
  createClient: ApiClientFactory,
  signal: AbortSignal,
) {
  if (typeof AudioEncoder === "undefined" || typeof AudioData === "undefined") {
    return null;
  }
  const support = await AudioEncoder.isConfigSupported(opus);
  signal.throwIfAborted();
  if (!support.supported) {
    return null;
  }

  let current = createClip(createClient, signal);
  const clips = [current];
  let next = 0;
  let available = 0;
  let staging = true;
  let pending: Promise<void> | undefined;

  async function encode(input: Float32Array<ArrayBuffer>, owner: AbortSignal) {
    let first = 0;
    while (first < input.length) {
      if (current.samples === clipSamples) {
        await current.seal();
        owner.throwIfAborted();
        signal.throwIfAborted();
        current = createClip(createClient, signal);
        clips.push(current);
      }
      const end = Math.min(input.length, first + clipSamples - current.samples);
      current.encode(input.subarray(first, end));
      first = end;
    }
    next++;
  }

  async function drain(owner: AbortSignal, sending: boolean) {
    while (next < available && (staging || sending) && !current.unavailable) {
      const chunks = await readVoiceDraftChunks(
        key,
        recordingId,
        next,
        available,
      );
      owner.throwIfAborted();
      for (const chunk of chunks) {
        if ((!staging && !sending) || current.unavailable) {
          return;
        }
        await encode(new Float32Array(chunk), owner);
        owner.throwIfAborted();
        await current.stage(owner, sending);
      }
    }
  }

  async function stage(input: Float32Array<ArrayBuffer>) {
    if (next === available - 1) {
      await encode(input, signal);
    }
    signal.throwIfAborted();
    if (staging) {
      await current.stage(signal, false);
      await drain(signal, false);
    }
    pending = undefined;
  }

  return {
    recordingId,
    stopStaging() {
      staging = false;
    },
    takePending() {
      staging = false;
      const task = pending;
      pending = undefined;
      return task;
    },
    push(input: Float32Array<ArrayBuffer>, chunkCount: number) {
      available = chunkCount;
      if (signal.aborted || pending || !staging || current.unavailable) {
        return;
      }
      const task = createDeferredPromise<void>({ rejection: "owner" }, signal);
      pending = task.promise;
      task.resolve(stage(input));
    },
    async finish(recording: VoiceDraftRecordingRecord, owner: AbortSignal) {
      staging = false;
      available = recording.chunkCount;
      await drain(owner, true);
      owner.throwIfAborted();
      await current.seal();
      owner.throwIfAborted();
      if (
        clips.some((clip) => {
          return clip.unavailable;
        }) ||
        (clips.length - 1) * clipSamples + current.samples !==
          recording.sampleCount
      ) {
        return;
      }
      const ids: string[] = [];
      for (const clip of clips) {
        await clip.stage(owner, true);
        const id = await clip.finish(owner);
        if (!id) {
          return;
        }
        ids.push(id);
      }
      return ids;
    },
    discard(owner: AbortSignal) {
      staging = false;
      for (const clip of clips) {
        clip.discard(owner);
      }
    },
  };
}
