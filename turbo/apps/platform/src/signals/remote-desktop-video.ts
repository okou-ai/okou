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
  if (!avc && !hevc) {
    throw new Error("Desktop requires an H.264 or HEVC decoder");
  }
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

type Feedback = (data: Uint8Array<ArrayBuffer>) => void;

function measurement(value: number | undefined) {
  return value === undefined || !Number.isFinite(value)
    ? 65_535
    : Math.min(65_534, Math.max(0, Math.round(value)));
}

function reportFeedback(
  send: Feedback,
  entry: RTCInboundRtpStreamStats,
  last: RTCInboundRtpStreamStats,
  bufferMs?: number,
  decodeMs?: number,
) {
  if (
    entry.packetsReceived === undefined ||
    last.packetsReceived === undefined ||
    entry.timestamp - last.timestamp > 2000
  ) {
    return;
  }
  const received = entry.packetsReceived - last.packetsReceived;
  const lost =
    entry.packetsLost === undefined || last.packetsLost === undefined
      ? undefined
      : Math.max(0, entry.packetsLost - last.packetsLost);
  // Static desktops have no continuous stream. A handful of packets cannot
  // establish a useful loss rate, and an idle interval must not imply recovery.
  if (received <= 0) {
    return;
  }
  const loss =
    lost !== undefined && received + lost >= 20
      ? (1000 * lost) / (received + lost)
      : undefined;
  const data = new Uint8Array(9);
  const view = new DataView(data.buffer);
  data[0] = 4;
  view.setUint16(1, measurement(loss));
  view.setUint16(
    3,
    measurement(entry.jitter === undefined ? undefined : entry.jitter * 1000),
  );
  view.setUint16(5, measurement(bufferMs));
  view.setUint16(7, measurement(decodeMs));
  send(data);
}

// SDP authenticates both DTLS fingerprints via the paired channel. Select
// exactly one path before capture starts. Never replay input on a new link.
export async function desktopVideo(
  channel: Channel,
  flags: number,
  codec: number,
  signal: AbortSignal,
  { stop, feedback }: { stop: () => void; feedback: Feedback },
) {
  if (!(flags & TRACK)) {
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
            if (entry && last && !signal.aborted) {
              reportFeedback(feedback, entry, last, bufferMs, decodeMs);
            }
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
