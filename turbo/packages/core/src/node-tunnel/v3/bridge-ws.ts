import { generateNonceBase64Url, verifyWsChallengeProof } from "./crypto";
import {
  ByteStreamChannel,
  decodeMuxFrame,
  encodeMuxFrame,
  INITIAL_STREAM_WINDOW,
  MAX_MUX_PAYLOAD,
  MuxFrameType,
  WINDOW_REFILL_THRESHOLD,
} from "./mux";
import type { BridgeConnectInfo } from "./bridge-wt";
import { NodeTunnelError, type NativeTunnelLink } from "../session";

export interface WebSocketLike {
  binaryType: string;
  readonly readyState: number;
  send(data: string | Uint8Array<ArrayBuffer>): void;
  close(code?: number, reason?: string): void;
  addEventListener(
    type: "open" | "close" | "error" | "message",
    listener: (event: {
      readonly data?: unknown;
      readonly reason?: string;
    }) => void,
  ): void;
}

export type WebSocketConstructor = new (url: string) => WebSocketLike;

export interface WebSocketBridgeOptions {
  readonly wsPort: number;
  readonly localEndpointId: string;
  readonly bridgeToken: string;
  readonly expectedTargetEndpointId: string;
  /**
   * Browser origin sent on the WebSocket upgrade handshake. Defaults to
   * `globalThis.location.origin` in browsers; Node/test callers pass the exact
   * `Origin` header sent on upgrade.
   */
  readonly origin?: string;
  readonly signal: AbortSignal;
  readonly WebSocketImpl?: WebSocketConstructor;
  readonly onDatagram?: (payload: Uint8Array) => void;
}

export interface WebSocketBridgeConnection {
  readonly link: NativeTunnelLink;
  readonly info: BridgeConnectInfo;
  readonly sendDatagram: (payload: Uint8Array) => void;
}

interface MuxStreamState {
  controller: ReadableStreamDefaultController<Uint8Array> | null;
  sendCredit: number;
  creditWaiters: (() => void)[];
  recvConsumedSinceWindow: number;
  closed: boolean;
  closeListeners: (() => void)[];
}

function toUint8Array(data: unknown): Uint8Array | null {
  if (data instanceof ArrayBuffer) {
    return new Uint8Array(data);
  }
  if (ArrayBuffer.isView(data)) {
    return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
  }
  return null;
}

/**
 * Connects to a local `127.0.0.1` `okou-node` WebSocket bridge, proves the
 * local bridge's Ed25519 identity over `(endpointId, wsPort, origin, nonce)`
 * BEFORE transmitting `bridgeToken`, and multiplexes streams over the 9-byte
 * binary mux with per-stream flow control.
 */
export function openWebSocketBridgeLink(
  options: WebSocketBridgeOptions,
): Promise<WebSocketBridgeConnection> {
  options.signal.throwIfAborted();
  if (options.wsPort <= 0 || options.wsPort > 65535) {
    return Promise.reject(
      new NodeTunnelError(
        "bridge_unavailable",
        "Local WebSocket bridge port is disabled",
      ),
    );
  }
  const WsCtor =
    options.WebSocketImpl ??
    (globalThis as { WebSocket?: WebSocketConstructor }).WebSocket;
  if (typeof WsCtor !== "function") {
    return Promise.reject(
      new NodeTunnelError(
        "unsupported",
        "WebSocket is not available in this environment",
      ),
    );
  }
  const origin =
    options.origin ??
    (typeof globalThis.location === "object" ? globalThis.location.origin : "");
  if (!origin) {
    return Promise.reject(
      new NodeTunnelError(
        "bridge_origin_missing",
        "Origin is required to verify the local WebSocket bridge challenge",
      ),
    );
  }

  return new Promise<WebSocketBridgeConnection>((resolve, reject) => {
    const url = `ws://127.0.0.1:${options.wsPort}/bridge`;
    const socket = new WsCtor(url);
    socket.binaryType = "arraybuffer";

    const nonce = generateNonceBase64Url(32);
    let phase: "await_proof" | "await_connected" | "mux" = "await_proof";
    let ended = false;
    let settled = false;
    let nextStreamId = 1;
    const streams = new Map<number, MuxStreamState>();

    let resolveClosed!: (reason: string) => void;
    const closed = new Promise<string>((done) => {
      resolveClosed = done;
    });

    const sendFrame = (frame: Parameters<typeof encodeMuxFrame>[0]) => {
      if (ended || socket.readyState !== 1) return;
      socket.send(encodeMuxFrame(frame));
    };

    const failStream = (streamId: number, error: Error) => {
      const state = streams.get(streamId);
      if (!state) return;
      streams.delete(streamId);
      state.closed = true;
      for (const wake of state.creditWaiters.splice(0)) wake();
      try {
        state.controller?.error(error);
      } catch {
        // controller may already be closed
      }
      for (const cb of state.closeListeners.splice(0)) cb();
    };

    const closeAll = (reason: string, error?: Error) => {
      if (ended) return;
      ended = true;
      options.signal.removeEventListener("abort", onAbort);
      const err = error ?? new NodeTunnelError("bridge_closed", reason);
      if (!settled) {
        settled = true;
        reject(err);
      }
      for (const streamId of Array.from(streams.keys())) {
        failStream(streamId, err);
      }
      try {
        socket.close(1000, reason.slice(0, 120));
      } catch {
        // ignore close errors
      }
      resolveClosed(reason);
    };

    const onAbort = () => {
      closeAll(
        "aborted",
        options.signal.reason instanceof Error
          ? options.signal.reason
          : new NodeTunnelError("cancelled", "Aborted"),
      );
    };
    options.signal.addEventListener("abort", onAbort, { once: true });

    const waitSendCredit = (state: MuxStreamState): Promise<void> => {
      if (state.sendCredit > 0 || state.closed || ended) {
        return Promise.resolve();
      }
      return new Promise<void>((wake) => {
        state.creditWaiters.push(wake);
      });
    };

    const link: NativeTunnelLink = {
      closed,
      get streamCount() {
        return streams.size;
      },
      close(reason) {
        closeAll(reason);
      },
      open() {
        if (ended || phase !== "mux") {
          return Promise.reject(
            new NodeTunnelError(
              "internal",
              "WebSocket bridge is not connected",
            ),
          );
        }
        const streamId = nextStreamId;
        nextStreamId += 1;

        const state: MuxStreamState = {
          controller: null,
          sendCredit: INITIAL_STREAM_WINDOW,
          creditWaiters: [],
          recvConsumedSinceWindow: 0,
          closed: false,
          closeListeners: [],
        };
        streams.set(streamId, state);
        sendFrame({ type: MuxFrameType.OPEN, streamId });

        const markClosed = () => {
          if (state.closed) return;
          state.closed = true;
          streams.delete(streamId);
          for (const wake of state.creditWaiters.splice(0)) wake();
          for (const cb of state.closeListeners.splice(0)) cb();
        };

        const readable = new ReadableStream<Uint8Array>({
          start(controller) {
            state.controller = controller;
          },
          pull() {
            if (state.recvConsumedSinceWindow >= WINDOW_REFILL_THRESHOLD) {
              const credit = state.recvConsumedSinceWindow;
              state.recvConsumedSinceWindow = 0;
              sendFrame({ type: MuxFrameType.WINDOW, streamId, credit });
            }
          },
          cancel() {
            if (!state.closed) {
              sendFrame({
                type: MuxFrameType.RESET,
                streamId,
                reason: "cancelled",
              });
              markClosed();
            }
          },
        });

        const writable = new WritableStream<Uint8Array>({
          async write(chunk) {
            let offset = 0;
            while (offset < chunk.byteLength) {
              if (state.closed || ended) {
                throw new NodeTunnelError("bridge_closed", "Stream closed");
              }
              await waitSendCredit(state);
              if (state.closed || ended) {
                throw new NodeTunnelError("bridge_closed", "Stream closed");
              }
              const maxChunk = Math.min(
                chunk.byteLength - offset,
                MAX_MUX_PAYLOAD,
                state.sendCredit,
              );
              const slice = chunk.subarray(offset, offset + maxChunk);
              state.sendCredit -= slice.byteLength;
              sendFrame({ type: MuxFrameType.DATA, streamId, payload: slice });
              offset += slice.byteLength;
            }
          },
          close() {
            if (!state.closed && !ended) {
              sendFrame({ type: MuxFrameType.FIN, streamId });
            }
          },
          abort(reason) {
            if (!state.closed) {
              sendFrame({
                type: MuxFrameType.RESET,
                streamId,
                reason:
                  reason instanceof Error ? reason.message : "write aborted",
              });
              markClosed();
            }
          },
        });

        return Promise.resolve(
          new ByteStreamChannel({
            readable,
            writable,
            abort(error) {
              sendFrame({
                type: MuxFrameType.RESET,
                streamId,
                reason: error.message,
              });
              failStream(streamId, error);
            },
            onClose(callback) {
              if (state.closed) {
                callback();
              } else {
                state.closeListeners.push(callback);
              }
            },
          }),
        );
      },
    };

    const sendDatagram = (payload: Uint8Array) => {
      if (ended || phase !== "mux") {
        throw new NodeTunnelError(
          "bridge_closed",
          "WebSocket bridge is not connected",
        );
      }
      sendFrame({ type: MuxFrameType.DGRAM, payload });
    };

    socket.addEventListener("open", () => {
      if (ended) return;
      socket.send(JSON.stringify({ type: "challenge", nonce }));
    });

    socket.addEventListener("error", () => {
      closeAll(
        "Local WebSocket bridge connection error",
        new NodeTunnelError(
          "bridge_unreachable",
          "Could not reach local WebSocket bridge",
        ),
      );
    });

    socket.addEventListener("close", (event) => {
      closeAll(event.reason || "Local WebSocket bridge closed");
    });

    const handleMuxData = (streamId: number, payload: Uint8Array) => {
      const state = streams.get(streamId);
      if (!state || state.closed) return;
      state.controller?.enqueue(new Uint8Array(payload));
      state.recvConsumedSinceWindow += payload.byteLength;
      if (state.recvConsumedSinceWindow >= WINDOW_REFILL_THRESHOLD) {
        const credit = state.recvConsumedSinceWindow;
        state.recvConsumedSinceWindow = 0;
        sendFrame({ type: MuxFrameType.WINDOW, streamId, credit });
      }
    };

    const handleMuxFin = (streamId: number) => {
      const state = streams.get(streamId);
      if (!state || state.closed) return;
      try {
        state.controller?.close();
      } catch {
        // already closed
      }
      state.closed = true;
      streams.delete(streamId);
      for (const cb of state.closeListeners.splice(0)) cb();
    };

    const handleMuxWindow = (streamId: number, credit: number) => {
      const state = streams.get(streamId);
      if (!state || state.closed) return;
      state.sendCredit += credit;
      for (const wake of state.creditWaiters.splice(0)) wake();
    };

    const handleMuxMessage = (data: unknown) => {
      const bytes = toUint8Array(data);
      if (!bytes) {
        closeAll("Unexpected text frame during mux phase");
        return;
      }
      let frame;
      try {
        frame = decodeMuxFrame(bytes);
      } catch (error) {
        closeAll(error instanceof Error ? error.message : "Invalid mux frame");
        return;
      }
      switch (frame.type) {
        case MuxFrameType.DATA:
          handleMuxData(frame.streamId, frame.payload);
          break;
        case MuxFrameType.FIN:
          handleMuxFin(frame.streamId);
          break;
        case MuxFrameType.RESET:
          failStream(
            frame.streamId,
            new NodeTunnelError(
              "stream_reset",
              frame.reason || "Stream reset by bridge",
            ),
          );
          break;
        case MuxFrameType.WINDOW:
          handleMuxWindow(frame.streamId, frame.credit);
          break;
        case MuxFrameType.DGRAM:
          options.onDatagram?.(new Uint8Array(frame.payload));
          break;
        case MuxFrameType.OPEN:
          break;
      }
    };

    const handleProofMessage = (message: Record<string, unknown>) => {
      if (
        message.type !== "proof" ||
        typeof message.endpointId !== "string" ||
        typeof message.signature !== "string"
      ) {
        closeAll("Expected proof frame from local WebSocket bridge");
        return;
      }
      if (message.endpointId !== options.localEndpointId) {
        closeAll(
          "Local bridge endpointId mismatch",
          new NodeTunnelError(
            "bridge_identity_invalid",
            "Local WebSocket bridge presented an unexpected endpoint identity",
          ),
        );
        return;
      }
      const signature = message.signature;
      phase = "await_connected";
      void verifyWsChallengeProof({
        localEndpointId: options.localEndpointId,
        wsPort: options.wsPort,
        origin,
        nonce,
        signature,
      })
        .then((valid) => {
          if (ended) return;
          if (!valid) {
            closeAll(
              "Invalid Ed25519 challenge proof",
              new NodeTunnelError(
                "bridge_identity_invalid",
                "Local WebSocket bridge failed Ed25519 identity proof; aborting before sending bridgeToken",
              ),
            );
            return;
          }
          // Proof verified — safe to release single-use bridgeToken.
          socket.send(
            JSON.stringify({
              type: "connect",
              bridgeToken: options.bridgeToken,
            }),
          );
        })
        .catch(() => {
          closeAll(
            "Ed25519 challenge verification failed",
            new NodeTunnelError(
              "bridge_identity_invalid",
              "Local WebSocket bridge Ed25519 verification errored; aborting before sending bridgeToken",
            ),
          );
        });
    };

    const handleConnectedMessage = (message: Record<string, unknown>) => {
      if (message.type !== "connected") {
        closeAll("Expected connected frame from local WebSocket bridge");
        return;
      }
      const targetEndpointId =
        typeof message.targetEndpointId === "string"
          ? message.targetEndpointId
          : "";
      if (targetEndpointId !== options.expectedTargetEndpointId) {
        closeAll(
          "Local bridge connected to unexpected target endpoint",
          new NodeTunnelError(
            "endpoint_mismatch",
            "Local WebSocket bridge connected to an unexpected endpoint",
          ),
        );
        return;
      }
      const info: BridgeConnectInfo = {
        targetEndpointId,
        path: typeof message.path === "string" ? message.path : "unknown",
        remoteAddr:
          typeof message.remoteAddr === "string" ? message.remoteAddr : null,
        rttMs: typeof message.rttMs === "number" ? message.rttMs : null,
      };
      phase = "mux";
      settled = true;
      options.signal.removeEventListener("abort", onAbort);
      resolve({ link, info, sendDatagram });
    };

    const handleHandshakeMessage = (data: unknown) => {
      if (typeof data !== "string") {
        closeAll(
          "Unexpected binary frame before bridge authentication completed",
        );
        return;
      }
      let message: Record<string, unknown>;
      try {
        const parsed: unknown = JSON.parse(data);
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
          throw new Error("Invalid bridge JSON");
        }
        message = parsed as Record<string, unknown>;
      } catch {
        closeAll("Malformed bridge handshake message");
        return;
      }
      if (message.type === "error") {
        const text =
          typeof message.message === "string"
            ? message.message
            : "Local bridge rejected handshake";
        closeAll(
          text,
          new NodeTunnelError(
            typeof message.code === "string" ? message.code : "bridge_rejected",
            text,
          ),
        );
        return;
      }
      if (phase === "await_proof") {
        handleProofMessage(message);
      } else {
        handleConnectedMessage(message);
      }
    };

    socket.addEventListener("message", (event) => {
      if (ended) return;
      if (phase === "mux") {
        handleMuxMessage(event.data);
      } else {
        handleHandshakeMessage(event.data);
      }
    });
  });
}
