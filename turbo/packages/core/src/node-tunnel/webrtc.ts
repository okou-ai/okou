import { createTunnelMux, SocketTransport, type TunnelLink } from "./links";

export const STUN = "stun:stun.cloudflare.com:3478";
export const LABEL = "okou-node-v2";

interface Peer {
  readonly connectionState: string;
  readonly iceConnectionState?: string;
  addEventListener(
    type: "connectionstatechange" | "iceconnectionstatechange",
    listener: () => void,
  ): void;
  close(): void;
}

interface Channel {
  binaryType: string;
  readonly readyState: string;
  readonly bufferedAmount: number;
  addEventListener(
    type: "open" | "error" | "close",
    listener: () => void,
  ): void;
  addEventListener(
    type: "message",
    listener: (event: { data: unknown }) => void,
  ): void;
}

export type WebRtcStage = "trickle" | "offer" | "answer" | "ice" | "channel";

export interface RtcChannels {
  readonly offer: string;
  readonly answer: string;
}

export interface Exchange {
  channels: RtcChannels;
  token: string;
  signal: AbortSignal;
  onStage?: (stage: WebRtcStage) => void;
  failed: () => void;
}

export interface PreparedRtc extends Disposable {
  readonly session: string;
  take(): {
    peer: Peer;
    channel: Channel;
    send(data: Uint8Array<ArrayBuffer>): void;
    start(exchange: Exchange): Promise<void>;
  };
}

export function openWebRtcLink(
  transportOptions:
    | { rtc: PreparedRtc; channels: RtcChannels; token: string }
    | { socket: string },
  signal: AbortSignal,
  onStage?: (stage: WebRtcStage) => void,
): Promise<TunnelLink> {
  signal.throwIfAborted();
  return new Promise((resolve, reject) => {
    const { peer, channel, send, start } =
      "socket" in transportOptions
        ? answerNode(transportOptions.socket)
        : legacyOffer(transportOptions);
    const exchange = new AbortController();
    channel.binaryType = "arraybuffer";
    let finish!: (reason: string) => void;
    const closed = new Promise<string>((done) => {
      finish = done;
    });
    let ended = false;
    let mux: TunnelLink["mux"] | undefined;
    const abort = () => {
      return close("WebRTC connection cancelled");
    };
    const close = (reason: string) => {
      if (ended) return;
      ended = true;
      signal.removeEventListener("abort", abort);
      exchange.abort();
      const error = new Error(reason);
      reject(error);
      finish(reason);
      mux?.abort(error);
      transport.onTransportClosed(error);
      peer.close();
    };
    const transport = new SocketTransport({
      get readyState() {
        return channel.readyState === "open" ? 1 : 3;
      },
      get bufferedAmount() {
        return channel.bufferedAmount;
      },
      send(data) {
        for (let i = 0; i < data.length; i += 16384)
          send(data.subarray(i, i + 16384));
      },
      close: () => {
        return close("WebRTC transport closed");
      },
    });
    channel.addEventListener("message", ({ data }) => {
      if (data instanceof ArrayBuffer) transport.onData(new Uint8Array(data));
      else close("Invalid WebRTC data");
    });
    const disconnected = () => {
      return close("WebRTC channel closed");
    };
    channel.addEventListener("error", disconnected);
    channel.addEventListener("close", disconnected);
    peer.addEventListener("connectionstatechange", () => {
      if (["disconnected", "failed", "closed"].includes(peer.connectionState))
        close("WebRTC disconnected");
    });
    if (onStage) {
      peer.addEventListener("iceconnectionstatechange", () => {
        if (
          !ended &&
          (peer.iceConnectionState === "connected" ||
            peer.iceConnectionState === "completed")
        ) {
          onStage("ice");
        }
      });
    }
    channel.addEventListener("open", () => {
      if (ended) return;
      signal.removeEventListener("abort", abort);
      exchange.abort();
      onStage?.("channel");
      mux = createTunnelMux(transport);
      resolve({ mux, closed, close });
    });
    signal.addEventListener("abort", abort, { once: true });
    const failed = () => {
      if (!exchange.signal.aborted) close("WebRTC signaling failed");
    };
    onStage?.("trickle");
    void start({ signal: exchange.signal, onStage, failed }).catch(failed);
  });
}

type Setup = Omit<Exchange, "channels" | "token">;
function legacyOffer({
  rtc,
  channels,
  token,
}: {
  rtc: PreparedRtc;
  channels: RtcChannels;
  token: string;
}) {
  const direct = rtc.take();
  return {
    ...direct,
    start: (setup: Setup) => {
      return direct.start({ ...setup, channels, token });
    },
  };
}

// The host gathered the offer before this session. An agreed channel ID
// gives both sides a channel before the DTLS handshake completes.
function answerNode(url: string): ReturnType<typeof legacyOffer> {
  const peer = new RTCPeerConnection({ iceServers: [{ urls: STUN }] });
  const channel = peer.createDataChannel(LABEL, { negotiated: true, id: 0 });
  return {
    peer,
    channel,
    send: (data: Uint8Array<ArrayBuffer>) => {
      return channel.send(data);
    },
    async start({ signal, onStage, failed }: Setup) {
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
