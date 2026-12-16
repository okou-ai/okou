import {
  LABEL,
  STUN,
  type AnswerNode,
  type Exchange,
  type PreparedRtc,
} from "./webrtc";

export interface RtcSignaling {
  readonly session: string;
  subscribe(
    name: string,
    receive: (data: unknown) => void,
    signal: AbortSignal,
  ): Promise<void>;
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
): PreparedRtc | undefined {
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
    take() {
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

// The host gathered the offer before this session. An agreed channel ID
// gives both sides a channel before the DTLS handshake completes.
export function answerNode(url: string): ReturnType<AnswerNode> {
  const peer = new RTCPeerConnection({ iceServers: [{ urls: STUN }] });
  const channel = peer.createDataChannel(LABEL, { negotiated: true, id: 0 });
  return {
    peer,
    channel,
    send: (data: Uint8Array<ArrayBuffer>) => {
      return channel.send(data);
    },
    async start({ signal, onStage, failed }) {
      const ws = new WebSocket(url);
      signal.addEventListener(
        "abort",
        () => {
          peer.onicecandidate = null;
          ws.close();
        },
        { once: true },
      );
      ws.addEventListener("close", failed);
      ws.addEventListener("error", failed);
      let count = 0;
      const send = (frame: object) => {
        if (signal.aborted) return;
        if (ws.readyState !== WebSocket.OPEN || count >= 128) {
          failed();
          return;
        }
        ws.send(JSON.stringify(frame));
        count++;
      };
      const accept = async (sdp: string) => {
        onStage?.("offer");
        await peer.setRemoteDescription({ type: "offer", sdp });
        signal.throwIfAborted();
        const answer = await peer.createAnswer();
        const pending: string[] = [];
        let sent = false;
        const candidate = (value: string) => {
          return send({ kind: "candidate", value });
        };
        peer.onicecandidate = ({ candidate: ice }) => {
          if (!ice) return;
          if (sent) candidate(ice.candidate);
          else pending.push(ice.candidate);
        };
        await peer.setLocalDescription(answer);
        signal.throwIfAborted();
        send({ kind: "answer", value: answer.sdp });
        sent = true;
        onStage?.("answer");
        for (const value of pending) candidate(value);
      };
      ws.addEventListener(
        "message",
        ({ data }) => {
          if (typeof data !== "string" || signal.aborted) {
            failed();
            return;
          }
          void accept(data).catch(failed);
        },
        { once: true },
      );
    },
  };
}
