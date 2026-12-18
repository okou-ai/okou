import type { StreamMuxer } from "@libp2p/interface";
import { logger } from "@libp2p/logger";
import { AbstractMessageStream } from "@libp2p/utils";
import { yamux } from "@libp2p/yamux";
import type { Uint8ArrayList } from "uint8arraylist";

import { MAX_STREAMS } from "./protocol";
import { Channel } from "./frames";
import type { NativeTunnelLink } from "./session";

export function yamuxSessionLink(link: TunnelLink): NativeTunnelLink {
  return {
    closed: link.closed,
    close: (reason, mode) => {
      link.close(reason, mode);
    },
    get streamCount() {
      return link.mux.streams.length;
    },
    async open() {
      return new Channel(await link.mux.createStream());
    },
    ping(signal) {
      return link.mux.ping({ signal });
    },
  };
}

export interface RelayLinkOptions {
  /** The relay accepted the WebSocket. The other peer may still be absent. */
  readonly onConnected?: () => void;
  readonly pairTimeoutMs?: number;
  readonly heartbeatIntervalMs?: number;
  readonly relaySilenceTimeoutMs?: number;
}

export interface TunnelLink {
  readonly mux: StreamMuxer & {
    ping(options: { signal: AbortSignal }): Promise<number>;
  };
  readonly closed: Promise<string>;
  close(reason: string, mode?: "normal" | "abort"): void;
}

export function createTunnelMux(
  transport: AbstractMessageStream,
): TunnelLink["mux"] {
  return yamux({
    maxInboundStreams: 0,
    maxOutboundStreams: MAX_STREAMS + 1,
    streamOptions: { maxStreamWindowSize: 1024 * 1024 },
  })().createStreamMuxer(transport);
}

export class SocketTransport extends AbstractMessageStream {
  private monitor?: ReturnType<typeof setInterval>;

  constructor(
    private readonly socket: {
      readonly readyState: number;
      readonly bufferedAmount: number;
      send(data: Uint8Array<ArrayBuffer>): void;
      close(): void;
    },
  ) {
    super({
      direction: "outbound",
      log: logger("okou:tunnel"),
    });
    this.addEventListener("close", () => {
      clearInterval(this.monitor);
      socket.close();
    });
  }

  sendData(data: Uint8ArrayList) {
    if (this.socket.readyState === 1)
      this.socket.send(new Uint8Array(data.subarray()));
    const canSendMore = this.socket.bufferedAmount < 512 * 1024;
    if (!canSendMore && this.monitor === undefined) {
      this.monitor = setInterval(() => {
        if (this.socket.bufferedAmount < 256 * 1024) {
          clearInterval(this.monitor);
          this.monitor = undefined;
          this.safeDispatchEvent("drain");
        }
      }, 5);
    }
    return { sentBytes: data.byteLength, canSendMore };
  }

  sendReset(): void {
    this.socket.close();
  }
  sendPause(): void {}
  sendResume(): void {}
  async close(): Promise<void> {
    this.socket.close();
  }
}

function connect(
  url: string,
  signal: AbortSignal,
  relay: RelayLinkOptions,
): Promise<TunnelLink> {
  signal.throwIfAborted();
  return new Promise((resolve, reject) => {
    const socket = new WebSocket(url);
    socket.binaryType = "arraybuffer";
    const transport = new SocketTransport(socket);
    let mux: TunnelLink["mux"] | undefined;
    let onConnected = relay.onConnected;
    const accepted = () => {
      const notify = onConnected;
      onConnected = undefined;
      notify?.();
    };
    let ended = false;
    let lastHeard = Date.now();
    let heartbeat: ReturnType<typeof setInterval> | undefined;
    let settle!: (reason: string) => void;
    const closed = new Promise<string>((done) => {
      settle = done;
    });
    const close = (
      reason: string,
      mode: "normal" | "abort" | "remote" = "normal",
    ) => {
      if (ended) return;
      ended = true;
      clearInterval(heartbeat);
      clearTimeout(timer);
      signal.removeEventListener("abort", abort);
      reject(signal.aborted ? signal.reason : new Error(reason));
      const finish = (error?: Error) => {
        settle(reason);
        if (error) mux?.abort(error);
        transport.onTransportClosed(error);
      };
      // Node can deliver the last binary frame and the relay close notice
      // in one task. Stop the socket now but let pending Yamux readers
      // consume the final control message before abort discards its bytes.
      if (mode === "remote" && mux) {
        socket.close();
        setTimeout(() => {
          finish(new Error(reason));
        }, 0);
        return;
      }
      // A clean EOF on an unfinished request could hide a partial reply.
      if (!mux || mode === "abort" || mux.streams.length > 1)
        return finish(new Error(reason));
      void mux.close({ signal: AbortSignal.timeout(1000) }).then(() => {
        finish();
      }, finish);
    };
    const fail = (reason: string) => {
      close(reason, "abort");
    };
    const abort = () => {
      fail("aborted");
    };
    let timer = setTimeout(() => {
      fail("Timed out connecting to relay");
    }, 10_000);
    const ready = () => {
      if (ended) return;
      if (mux) {
        fail("Unexpected relay pairing");
        return;
      }
      // Yamux sends its first RTT probe immediately, so wait for a peer.
      mux = createTunnelMux(transport);
      clearTimeout(timer);
      signal.removeEventListener("abort", abort);
      resolve({ mux, closed, close });
    };
    signal.addEventListener("abort", abort, { once: true });
    transport.addEventListener("close", () => {
      fail("Tunnel transport closed");
    });
    socket.addEventListener("close", (event) => {
      fail(event.reason || "link closed");
    });
    socket.addEventListener("error", () => {
      fail(mux ? "link closed" : "Could not connect to the relay");
    });
    socket.addEventListener("open", () => {
      if (ended) return;
      clearTimeout(timer);
      timer = setTimeout(() => {
        fail("Timed out waiting for the node to pair");
      }, relay.pairTimeoutMs ?? 60_000);
      lastHeard = Date.now();
      heartbeat = setInterval(() => {
        if (Date.now() - lastHeard > (relay.relaySilenceTimeoutMs ?? 30_000)) {
          fail("Relay stopped responding");
        } else if (socket.readyState === 1) socket.send("ping");
      }, relay.heartbeatIntervalMs ?? 10_000);
      socket.send("ping");
    });
    socket.addEventListener("message", (event) => {
      if (ended) return;
      lastHeard = Date.now();
      const data: unknown = event.data;
      if (data instanceof ArrayBuffer || data instanceof Uint8Array) {
        if (mux) transport.onData(new Uint8Array(data));
        else fail("Unexpected data before pairing");
        return;
      }
      if (typeof data !== "string") {
        fail("Invalid tunnel message");
        return;
      }
      if (data === "pong") {
        accepted();
        return;
      }
      try {
        const message: unknown = JSON.parse(data);
        if (
          typeof message === "object" &&
          message !== null &&
          "type" in message
        ) {
          if (message.type === "paired") {
            accepted();
            ready();
            return;
          }
          if (message.type === "closed") {
            close(
              "reason" in message && typeof message.reason === "string"
                ? message.reason
                : "Pipe closed",
              "remote",
            );
            return;
          }
        }
      } catch {
        fail("Invalid relay message");
      }
    });
  });
}

export const RelayLink = {
  open(url: string, signal: AbortSignal, options: RelayLinkOptions = {}) {
    return connect(url, signal, options);
  },
};
