import type { PeerFactory, WebRtcStage } from "./webrtc";

export interface RtcSignaling {
  readonly session: string;
  subscribe(
    name: string,
    receive: (data: unknown) => void,
    signal: AbortSignal,
  ): Promise<void>;
}

export interface RtcChannels {
  readonly offer: string;
  readonly answer: string;
}

const LIMIT = 128;
interface Frame {
  seq: number;
  kind: string;
  value: string;
}

// REST writes can race each other and rewind can repeat live messages. Serialize
// application too: addIceCandidate cannot run until setRemoteDescription resolves.
export function answerInbox(
  peer: Pick<RTCPeerConnection, "setRemoteDescription" | "addIceCandidate">,
  onAnswer: () => void,
) {
  let next = 0;
  let applying = Promise.resolve();
  const pending = new Map<number, Frame>();
  return (data: unknown) => {
    if (
      !data ||
      typeof data !== "object" ||
      !("seq" in data) ||
      !("kind" in data) ||
      !("value" in data)
    )
      return applying;
    const { seq, kind, value } = data;
    if (
      typeof seq !== "number" ||
      !Number.isInteger(seq) ||
      seq < next ||
      seq >= LIMIT ||
      pending.has(seq) ||
      typeof kind !== "string" ||
      typeof value !== "string" ||
      value.length > 65536
    )
      return applying;
    pending.set(seq, { seq, kind, value });
    for (let frame = pending.get(next); frame; frame = pending.get(next)) {
      pending.delete(next++);
      const message = frame;
      applying = applying.then(async () => {
        if (message.seq === 0 && message.kind === "answer") {
          onAnswer();
          await peer.setRemoteDescription({
            type: "answer",
            sdp: message.value,
          });
        } else if (message.seq > 0 && message.kind === "candidate") {
          await peer.addIceCandidate({
            candidate: message.value,
            sdpMLineIndex: 0,
          });
        } else if (message.seq > 0 && message.kind === "end-of-candidates") {
          await peer.addIceCandidate(null);
        } else {
          throw new Error("Invalid WebRTC signal");
        }
      });
    }
    return applying;
  };
}

interface Exchange {
  channels: RtcChannels;
  token: string;
  signal: AbortSignal;
  onStage?: (stage: WebRtcStage) => void;
  failed: () => void;
}
async function publish({ channels, token, signal }: Exchange, data: Frame) {
  const response = await fetch(
    `https://rest.ably.io/channels/${channels.offer}/messages`,
    {
      method: "POST",
      signal,
      cache: "no-store",
      redirect: "error",
      headers: {
        Authorization: `Bearer ${token}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ name: "rtc", data }),
    },
  );
  if (!response.ok) throw new Error("WebRTC publish failed");
}

export const STUN = "stun:stun.cloudflare.com:3478";
export const LABEL = "okou-node-v2";

async function offerSdp(peer: RTCPeerConnection) {
  const offer = await peer.createOffer();
  await peer.setLocalDescription(offer);
  return offer.sdp;
}

// Gather only on user demand, in parallel with authorization. The grant is
// single-use. No SDP or addresses leave via signaling until both sides opt in.
export function prepareTrickle(
  realtime: RtcSignaling | undefined,
  owner: AbortSignal,
) {
  if (!realtime || !globalThis.RTCPeerConnection || owner.aborted) return;
  let peer: RTCPeerConnection;
  let channel: RTCDataChannel;
  try {
    peer = new RTCPeerConnection({ iceServers: [{ urls: STUN }] });
    channel = peer.createDataChannel(LABEL);
  } catch {
    return;
  }
  let available = true;
  const dispose = () => {
    if (!available) return;
    available = false;
    owner.removeEventListener("abort", dispose);
    peer.close();
  };
  owner.addEventListener("abort", dispose, { once: true });
  let next = 1;
  const candidates: Frame[] = [];
  let live: Exchange | undefined;
  peer.onicecandidate = ({ candidate }) => {
    if (next >= LIMIT) return;
    const value = candidate?.candidate ?? "";
    const frame = {
      seq: next++,
      kind: value ? "candidate" : "end-of-candidates",
      value,
    };
    if (live) void publish(live, frame).catch(live.failed);
    else candidates.push(frame);
    if (!value) peer.onicecandidate = null;
  };
  const offer = offerSdp(peer).catch(() => {
    return undefined;
  });
  return {
    session: realtime.session,
    [Symbol.dispose]: dispose,
    take(): ReturnType<PeerFactory> & {
      start(exchange: Exchange): Promise<void>;
    } {
      if (!available) throw new Error("WebRTC offer expired");
      available = false;
      owner.removeEventListener("abort", dispose);
      return {
        peer,
        channel,
        send(data) {
          channel.send(data);
        },
        async start(exchange) {
          const { channels, signal, failed, onStage } = exchange;
          signal.addEventListener(
            "abort",
            () => {
              peer.onicecandidate = null;
              live = undefined;
            },
            { once: true },
          );
          const receive = answerInbox(peer, () => {
            onStage?.("answer");
          });
          void realtime
            .subscribe(
              channels.answer,
              (data) => {
                if (!signal.aborted) void receive(data).catch(failed);
              },
              signal,
            )
            .catch(failed);
          const value = await offer;
          signal.throwIfAborted();
          if (!value) throw new Error("Missing WebRTC offer");
          live = exchange;
          onStage?.("offer");
          const sent = publish(exchange, { seq: 0, kind: "offer", value });
          for (const frame of candidates.splice(0))
            void publish(exchange, frame).catch(failed);
          await sent;
        },
      };
    },
  };
}
export type PreparedRtc = ReturnType<typeof prepareTrickle>;
