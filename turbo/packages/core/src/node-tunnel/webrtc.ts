import { createTunnelMux, SocketTransport, type TunnelLink } from "./links";

export const STUN = "stun:stun.cloudflare.com:3478";
export const LABEL = "okou-node-v2";

// The CLI supplies a Node implementation without installing browser globals.
interface Peer {
  readonly localDescription: { readonly sdp: string } | null;
  readonly iceGatheringState: string;
  readonly connectionState: string;
  readonly iceConnectionState?: string;
  addEventListener(
    type:
      | "icegatheringstatechange"
      | "connectionstatechange"
      | "iceconnectionstatechange",
    listener: () => void,
  ): void;
  setLocalDescription(): Promise<unknown>;
  setRemoteDescription(answer: { type: "answer"; sdp: string }): Promise<void>;
  close(): void | Promise<void>;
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

export type PeerFactory = (
  stun: string,
  label: string,
) => {
  peer: Peer;
  channel: Channel;
  send(data: Uint8Array<ArrayBuffer>): void;
};

export function nativePeer(): PeerFactory | undefined {
  type NativePeer = new (config: { iceServers: { urls: string }[] }) => Peer & {
    createDataChannel(
      label: string,
    ): Channel & { send(data: Uint8Array<ArrayBuffer>): void };
  };
  const Native = (globalThis as { RTCPeerConnection?: NativePeer })
    .RTCPeerConnection;
  if (!Native) return undefined;
  return (stun, label) => {
    const peer = new Native({ iceServers: [{ urls: stun }] });
    const channel = peer.createDataChannel(label);
    return {
      peer,
      channel,
      send: (data) => {
        return channel.send(data);
      },
    };
  };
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
  take(): ReturnType<PeerFactory> & {
    start(exchange: Exchange): Promise<void>;
  };
}

async function signalPeer(
  peer: Peer,
  pipeId: string,
  token: string,
  signal: AbortSignal,
  onStage?: (stage: WebRtcStage) => void,
) {
  const base = `https://rest.ably.io/channels/okou-rtc-${pipeId}`;
  const headers = {
    Authorization: `Bearer ${token}`,
    "Content-Type": "application/json",
  };
  await peer.setLocalDescription();
  if (peer.iceGatheringState !== "complete") {
    // Some networks return usable candidates but never finish gathering.
    // Publish what we have while the peer is still listening for an offer.
    await new Promise<void>((resolve) => {
      const timer = setTimeout(resolve, 350);
      peer.addEventListener("icegatheringstatechange", () => {
        if (peer.iceGatheringState === "complete") {
          clearTimeout(timer);
          resolve();
        }
      });
    });
  }
  signal.throwIfAborted();
  const sdp = peer.localDescription?.sdp;
  if (!sdp) throw new Error("Missing WebRTC offer");
  const options = {
    headers,
    signal,
    redirect: "error" as const,
    cache: "no-store" as const,
  };
  onStage?.("offer");
  const published = await fetch(`${base}-offer/messages`, {
    ...options,
    method: "POST",
    body: JSON.stringify({ name: "offer", data: sdp }),
  });
  if (!published.ok) throw new Error("WebRTC offer failed");
  let delay = 75;
  for (;;) {
    const response = await fetch(`${base}-answer/messages?limit=1`, options);
    if (!response.ok) throw new Error("WebRTC answer failed");
    const messages: unknown = await response.json();
    if (Array.isArray(messages) && messages.length) {
      const answer: unknown = messages[0]?.data;
      if (typeof answer !== "string") throw new Error("Invalid WebRTC answer");
      onStage?.("answer");
      await peer.setRemoteDescription({ type: "answer", sdp: answer });
      return;
    }
    await new Promise<void>((resolve) => {
      return setTimeout(resolve, delay);
    });
    delay = Math.min(300, delay * 2);
  }
}

export function openWebRtcLink(
  createPeer: PeerFactory,
  pipeId: string,
  token: string,
  signal: AbortSignal,
  {
    onStage,
    channels,
    rtc,
  }: {
    onStage?: (stage: WebRtcStage) => void;
    channels?: RtcChannels;
    rtc?: PreparedRtc;
  },
): Promise<TunnelLink> {
  signal.throwIfAborted();
  return new Promise((resolve, reject) => {
    const direct = channels ? rtc?.take() : undefined;
    if (channels && !direct) throw new Error("Missing WebRTC session");
    const { peer, channel, send } = direct ?? createPeer(STUN, LABEL);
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
      void Promise.resolve(peer.close()).catch(() => {
        // The link is already closed. A failed DTLS shutdown is terminal.
      });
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
    if (direct && channels) {
      onStage?.("trickle");
      void direct
        .start({ channels, token, signal: exchange.signal, onStage, failed })
        .catch(failed);
    } else {
      void signalPeer(peer, pipeId, token, exchange.signal, onStage).catch(
        failed,
      );
    }
  });
}
