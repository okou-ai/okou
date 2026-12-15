import type { secureDesktopStream } from "@okouai/core/node-tunnel/browser";
import { timeout } from "signal-timers";
import { createDeferredPromise, setLoop } from "./utils.ts";

type Channel = Awaited<ReturnType<typeof secureDesktopStream>>;
const AVC = 1;
const HEVC = 2;
const TRACK = 4;

// Chromium exposes this API on the window. Other browsers can decode the
// same access units directly in the worker over the existing paired link.
const { MediaStreamTrackProcessor: Processor } =
  globalThis as typeof globalThis & {
    MediaStreamTrackProcessor?: new (options: {
      track: MediaStreamTrack;
      maxBufferSize: number;
    }) => {
      readable: ReadableStream<VideoFrame>;
    };
  };

function codecs(codec: number) {
  const offered = RTCRtpReceiver.getCapabilities("video")?.codecs ?? [];
  return offered.filter(({ mimeType, sdpFmtpLine }) => {
    if (codec === HEVC) {
      return (
        mimeType.toLowerCase() === "video/h265" &&
        !/profile-id=[2-9]/iu.test(sdpFmtpLine ?? "")
      );
    }
    return (
      mimeType.toLowerCase() === "video/h264" &&
      sdpFmtpLine?.includes("packetization-mode=1") &&
      /profile-level-id=42/iu.test(sdpFmtpLine)
    );
  });
}

async function supported(codec: string) {
  if (typeof VideoDecoder === "undefined") {
    return false;
  }
  const [result] = await Promise.allSettled([
    VideoDecoder.isConfigSupported({ codec, optimizeForLatency: true }),
  ]);
  return result.status === "fulfilled" && result.value.supported;
}

export async function desktopCapabilities(direct: boolean) {
  const [avc, hevc] = await Promise.all([
    supported("avc1.42e02a"),
    supported("hvc1.1.6.L153.B0"),
  ]);
  const track =
    direct &&
    Processor &&
    typeof RTCRtpReceiver !== "undefined" &&
    avc &&
    codecs(AVC).length > 0;
  return (
    (track ? TRACK : 0) |
    (avc ? AVC : 0) |
    (hevc && (!track || codecs(HEVC).length) ? HEVC : 0)
  );
}

function waitForPeer(
  peer: RTCPeerConnection,
  gathering: boolean,
  signal: AbortSignal,
) {
  const ready = createDeferredPromise<void>({ rejection: "owner" }, signal);
  function check() {
    if (ready.settled()) {
      return;
    }
    if (
      gathering
        ? peer.iceGatheringState === "complete"
        : peer.connectionState === "connected"
    ) {
      ready.resolve();
    } else if (
      peer.connectionState === "failed" ||
      peer.connectionState === "closed"
    ) {
      ready.reject(new Error("Desktop video connection failed"));
    }
  }
  peer.addEventListener(
    gathering ? "icegatheringstatechange" : "connectionstatechange",
    check,
    { signal },
  );
  timeout(
    () => {
      if (!ready.settled()) {
        ready.reject(new Error("Desktop video setup timed out"));
      }
    },
    2500,
    { signal },
  );
  check();
  return ready.promise;
}

async function offer(
  peer: RTCPeerConnection,
  codec: number,
  signal: AbortSignal,
) {
  const video = peer.addTransceiver("video", { direction: "recvonly" });
  video.setCodecPreferences(codecs(codec));
  await peer.setLocalDescription(await peer.createOffer());
  await waitForPeer(peer, true, signal);
  return new TextEncoder().encode(peer.localDescription?.sdp);
}

async function accept(
  peer: RTCPeerConnection,
  sdp: string,
  signal: AbortSignal,
) {
  await peer.setRemoteDescription({ type: "answer", sdp });
  await waitForPeer(peer, false, signal);
  const receiver = peer.getReceivers()[0];
  if (!receiver || !Processor) {
    throw new Error("Missing desktop video receiver");
  }
  if ("jitterBufferTarget" in receiver) {
    receiver.jitterBufferTarget = 0;
  }
  return new Processor({ track: receiver.track, maxBufferSize: 1 }).readable;
}

// WebRTC reports cumulative seconds. Show the last interval per picture,
// leaving unsupported measurements and idle intervals blank.
function perFrame(
  total?: number,
  count?: number,
  previousTotal?: number,
  previousCount?: number,
) {
  if (
    total === undefined ||
    count === undefined ||
    previousTotal === undefined ||
    previousCount === undefined ||
    count <= previousCount ||
    total < previousTotal
  ) {
    return undefined;
  }
  return (1000 * (total - previousTotal)) / (count - previousCount);
}

// SDP authenticates both DTLS fingerprints via the paired channel. Select
// exactly one path before capture starts. Never replay input on a new link.
export async function desktopVideo(
  channel: Channel,
  flags: number,
  codec: number,
  signal: AbortSignal,
  stop: () => void,
) {
  if (!(flags & TRACK) || codec === 3) {
    await channel.write(new Uint8Array(4));
    return undefined;
  }
  const peer = new RTCPeerConnection({ iceServers: [] });
  signal.addEventListener(
    "abort",
    () => {
      peer.close();
    },
    { once: true },
  );
  const [result] = await Promise.allSettled([offer(peer, codec, signal)]);
  const bytes = result.status === "fulfilled" ? result.value : new Uint8Array();
  const message = new Uint8Array(4 + bytes.length);
  new DataView(message.buffer).setUint32(0, bytes.length);
  message.set(bytes, 4);
  await channel.write(message);
  if (bytes.length) {
    const length = new DataView((await channel.read(4)).buffer).getUint32(0);
    if (length > 65_536) {
      throw new Error("Invalid video answer");
    }
    if (length) {
      const sdp = new TextDecoder().decode(await channel.read(length));
      const [answer] = await Promise.allSettled([accept(peer, sdp, signal)]);
      await channel.write(Uint8Array.of(Number(answer.status === "fulfilled")));
      if (answer.status === "fulfilled") {
        peer.addEventListener(
          "connectionstatechange",
          () => {
            if (peer.connectionState === "failed") {
              stop();
            }
          },
          { signal },
        );
        let received = 0;
        let previous: RTCInboundRtpStreamStats | undefined;
        let bufferMs: number | undefined;
        let decodeMs: number | undefined;
        setLoop(
          async () => {
            const report = await peer.getStats();
            const entry = Array.from(
              report.values() as Iterable<RTCInboundRtpStreamStats>,
            ).find((item) => {
              return item.type === "inbound-rtp" && item.kind === "video";
            });
            received = entry?.bytesReceived ?? received;
            const last = entry?.id === previous?.id ? previous : undefined;
            bufferMs = perFrame(
              entry?.jitterBufferDelay,
              entry?.jitterBufferEmittedCount,
              last?.jitterBufferDelay,
              last?.jitterBufferEmittedCount,
            );
            decodeMs = perFrame(
              entry?.totalDecodeTime,
              entry?.framesDecoded,
              last?.totalDecodeTime,
              last?.framesDecoded,
            );
            previous = entry;
            return false;
          },
          500,
          signal,
        );
        return {
          stream: answer.value,
          get bufferMs() {
            return bufferMs;
          },
          get decodeMs() {
            return decodeMs;
          },
          get received() {
            return received;
          },
        };
      }
    }
  }
  peer.close();
  return undefined;
}
