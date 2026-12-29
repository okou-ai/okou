import { uploadsContract } from "@okouai/api-contracts/client/uploads";
import type { ApiClientFactory } from "../api-client.ts";
import { createDeferredPromise, detach, Reason } from "../utils.ts";
import { accept } from "../../lib/accept.ts";
import { isNetworkRequestError } from "../../lib/network-error.ts";

const batchSize = 250; // Five seconds of 20 ms packets.

// A single outstanding PATCH owns the front of the queue. In particular,
// don't drop a batch if its response was lost just before Send.
function createPacketQueue(
  recordingId: string,
  createClient: ApiClientFactory,
  signal: AbortSignal,
) {
  const client = createClient(uploadsContract);
  const packets: string[] = [];
  let offset = 0;
  let started = false;
  let staging = true;
  let unavailable = false;
  let receipt: string | undefined;
  let pending: Promise<void> | undefined;

  async function append(owner: AbortSignal, samples?: number) {
    const batch = packets.slice(0, batchSize);
    started = true;
    const response = await accept(
      client.voice({
        body: { recordingId, offset, packets: batch, samples },
        fetchOptions: { signal: owner },
      }),
      [200, 409, 503],
      owner,
      { showErrorToast: !staging },
    );
    owner.throwIfAborted();
    // The prefix expired or this deployment has no native R2 binding.
    // The PCM draft is still complete and can use the ordinary upload.
    if (response.status !== 200) {
      unavailable = true;
      return;
    }
    if (
      response.body.offset !== offset + batch.length ||
      (samples !== undefined && !response.body.fileId)
    ) {
      throw new Error("Incomplete voice upload");
    }
    offset = response.body.offset;
    packets.splice(0, batch.length);
    receipt = response.body.fileId;
  }

  async function stage() {
    while (staging && !unavailable && packets.length >= batchSize) {
      await append(signal);
    }
    pending = undefined;
  }

  return {
    push(chunk: EncodedAudioChunk) {
      if (signal.aborted || unavailable) {
        return;
      }
      const bytes = new Uint8Array(chunk.byteLength);
      chunk.copyTo(bytes);
      packets.push(btoa(String.fromCharCode(...bytes)));
      if (!pending && staging && packets.length >= batchSize) {
        const drain = createDeferredPromise<void>(
          { rejection: "owner" },
          signal,
        );
        pending = drain.promise;
        drain.resolve(stage());
      }
    },
    stopStaging() {
      staging = false;
    },
    get pending() {
      return pending;
    },
    async finish(samples: number, owner: AbortSignal) {
      if (receipt) {
        return receipt;
      }
      while (!unavailable && packets.length > batchSize) {
        await append(owner);
      }
      if (!unavailable && packets.length) {
        await append(owner, samples);
      }
      return receipt;
    },
    discard(owner: AbortSignal) {
      staging = false;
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

// PCM persistence owns recovery. Never block the microphone or IndexedDB
// behind a network request.
export async function startVoiceUpload(
  recordingId: string,
  createClient: ApiClientFactory,
  signal: AbortSignal,
) {
  if (typeof AudioEncoder === "undefined" || typeof AudioData === "undefined") {
    return null;
  }
  const opus: AudioEncoderConfig = {
    codec: "opus",
    sampleRate: 16_000,
    numberOfChannels: 1,
    bitrate: 32_000,
    opus: { frameDuration: 20_000 },
  };
  const support = await AudioEncoder.isConfigSupported(opus);
  signal.throwIfAborted();
  if (!support.supported) {
    return null;
  }

  const queue = createPacketQueue(recordingId, createClient, signal);
  let samples = 0;
  let failed = false;
  let closed = false;
  const encoder = new AudioEncoder({
    output: queue.push,
    error() {
      failed = true;
    },
  });
  encoder.configure(opus);
  function close() {
    closed = true;
    signal.removeEventListener("abort", abort);
    if (encoder.state !== "closed") {
      encoder.close();
    }
  }
  function abort() {
    failed = true;
    close();
  }
  signal.addEventListener("abort", abort, { once: true });

  return {
    recordingId,
    stopStaging: queue.stopStaging,
    push(input: Float32Array, sampleCount: number) {
      if (closed || failed || sampleCount <= samples) {
        return;
      }
      const data = input.slice(0, sampleCount - samples);
      const frame = new AudioData({
        format: "f32",
        sampleRate: 16_000,
        numberOfChannels: 1,
        numberOfFrames: data.length,
        timestamp: Math.round((samples * 1_000_000) / 16_000),
        data,
      });
      encoder.encode(frame);
      frame.close();
      samples += data.length;
    },
    async finish(count: number, owner: AbortSignal) {
      if (!closed && !failed) {
        queue.stopStaging();
        const [flushed, staged] = await Promise.allSettled([
          encoder.flush(),
          queue.pending,
        ]);
        close();
        failed = failed || flushed.status === "rejected";
        // Replay an unacknowledged batch on explicit Send only when the
        // response was lost. A server rejection or cancellation must surface.
        if (
          staged.status === "rejected" &&
          !isNetworkRequestError(staged.reason)
        ) {
          throw staged.reason;
        }
      }
      owner.throwIfAborted();
      if (failed || count !== samples) {
        close();
        queue.discard(owner);
        return;
      }
      return queue.finish(count, owner);
    },
    discard: queue.discard,
  };
}
