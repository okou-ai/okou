import { decodeBase64Url } from "./crypto";
import { ByteStreamChannel } from "./mux";
import { NodeTunnelError, type NativeTunnelLink } from "../session";

export interface WebTransportBidiStreamLike {
  readonly readable: ReadableStream<Uint8Array>;
  readonly writable: WritableStream<Uint8Array>;
}

export interface WebTransportDatagramDuplexLike {
  readonly readable: ReadableStream<Uint8Array>;
  readonly writable: WritableStream<Uint8Array>;
}

export interface WebTransportLike {
  readonly ready: Promise<void>;
  readonly closed: Promise<unknown>;
  readonly datagrams?: WebTransportDatagramDuplexLike;
  createBidirectionalStream(): Promise<WebTransportBidiStreamLike>;
  close(closeInfo?: { closeCode?: number; reason?: string }): void;
}

export interface WebTransportConstructorOptions {
  readonly serverCertificateHashes?: readonly {
    readonly algorithm: "sha-256";
    readonly value: BufferSource;
  }[];
}

export type WebTransportConstructor = new (
  url: string,
  options?: WebTransportConstructorOptions,
) => WebTransportLike;

export interface BridgeConnectInfo {
  readonly targetEndpointId: string;
  readonly path: string;
  readonly remoteAddr: string | null;
  readonly rttMs: number | null;
}

export interface WebTransportBridgeOptions {
  readonly wtPort: number;
  readonly wtCertSha256: string;
  readonly bridgeToken: string;
  readonly expectedTargetEndpointId: string;
  readonly signal: AbortSignal;
  readonly WebTransportImpl?: WebTransportConstructor;
  readonly onDatagram?: (payload: Uint8Array) => void;
}

export interface WebTransportBridgeConnection {
  readonly link: NativeTunnelLink;
  readonly info: BridgeConnectInfo;
  readonly sendDatagram: (payload: Uint8Array) => Promise<void>;
}

const encoder = new TextEncoder();
const decoder = new TextDecoder();

function resolveWebTransportCtor(
  explicit?: WebTransportConstructor,
): WebTransportConstructor | null {
  if (explicit) {
    return explicit;
  }
  const candidate = (globalThis as { WebTransport?: WebTransportConstructor })
    .WebTransport;
  return typeof candidate === "function" ? candidate : null;
}

function raceWithSignal<T>(
  promise: Promise<T>,
  signal: AbortSignal,
): Promise<T> {
  if (signal.aborted) {
    return Promise.reject(
      signal.reason instanceof Error
        ? signal.reason
        : new NodeTunnelError("cancelled", "Aborted"),
    );
  }
  return new Promise<T>((resolve, reject) => {
    const onAbort = () => {
      reject(
        signal.reason instanceof Error
          ? signal.reason
          : new NodeTunnelError("cancelled", "Aborted"),
      );
    };
    signal.addEventListener("abort", onAbort, { once: true });
    promise.then(
      (value) => {
        signal.removeEventListener("abort", onAbort);
        resolve(value);
      },
      (error: unknown) => {
        signal.removeEventListener("abort", onAbort);
        reject(error);
      },
    );
  });
}

async function readFramedJson(
  reader: ReadableStreamDefaultReader<Uint8Array>,
  signal: AbortSignal,
): Promise<Record<string, unknown>> {
  let buffer = new Uint8Array(0);
  const append = (chunk: Uint8Array) => {
    const merged = new Uint8Array(buffer.byteLength + chunk.byteLength);
    merged.set(buffer, 0);
    merged.set(chunk, buffer.byteLength);
    buffer = merged;
  };
  const readAtLeast = async (need: number) => {
    while (buffer.byteLength < need) {
      const next = await raceWithSignal(reader.read(), signal);
      if (next.done) {
        throw new NodeTunnelError(
          "bridge_eof",
          "Local WebTransport bridge closed during auth handshake",
        );
      }
      append(next.value);
    }
  };
  await readAtLeast(4);
  const length = new DataView(buffer.buffer, buffer.byteOffset, 4).getUint32(
    0,
    false,
  );
  if (length === 0 || length > 64 * 1024) {
    throw new NodeTunnelError(
      "protocol_error",
      "Invalid auth reply length from local WebTransport bridge",
    );
  }
  await readAtLeast(4 + length);
  const payload = buffer.subarray(4, 4 + length);
  const parsed: unknown = JSON.parse(decoder.decode(payload));
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new NodeTunnelError(
      "protocol_error",
      "Malformed auth reply from local WebTransport bridge",
    );
  }
  return parsed as Record<string, unknown>;
}

/**
 * Connects to a local `127.0.0.1` `okou-node` WebTransport bridge pinned to
 * the node-signed SHA-256 certificate hash (`serverCertificateHashes`), performs
 * the Auth Stream `bridgeToken` exchange, and returns a `NativeTunnelLink`
 * mapping every bidi stream 1:1 onto the remote `iroh` QUIC connection.
 */
export async function openWebTransportBridgeLink(
  options: WebTransportBridgeOptions,
): Promise<WebTransportBridgeConnection> {
  options.signal.throwIfAborted();
  if (options.wtPort <= 0 || options.wtPort > 65535) {
    throw new NodeTunnelError(
      "bridge_unavailable",
      "Local WebTransport bridge port is disabled",
    );
  }
  const Ctor = resolveWebTransportCtor(options.WebTransportImpl);
  if (!Ctor) {
    throw new NodeTunnelError(
      "unsupported",
      "WebTransport is not available in this browser",
    );
  }
  const certHash = decodeBase64Url(options.wtCertSha256);
  if (certHash.byteLength !== 32) {
    throw new NodeTunnelError(
      "bridge_cert_invalid",
      "Invalid WebTransport certificate hash length",
    );
  }

  const url = `https://127.0.0.1:${options.wtPort}/bridge`;
  const transport = new Ctor(url, {
    serverCertificateHashes: [{ algorithm: "sha-256", value: certHash }],
  });

  const abortDuringSetup = () => {
    try {
      transport.close({ closeCode: 0, reason: "aborted" });
    } catch {
      // ignore close errors during setup abort
    }
  };
  options.signal.addEventListener("abort", abortDuringSetup, { once: true });

  try {
    await raceWithSignal(transport.ready, options.signal);

    const authStream = await raceWithSignal(
      transport.createBidirectionalStream(),
      options.signal,
    );
    const authWriter = authStream.writable.getWriter();
    const authPayload = encoder.encode(
      JSON.stringify({ bridgeToken: options.bridgeToken }),
    );
    const authFrame = new Uint8Array(4 + authPayload.byteLength);
    new DataView(authFrame.buffer).setUint32(0, authPayload.byteLength, false);
    authFrame.set(authPayload, 4);
    await raceWithSignal(authWriter.write(authFrame), options.signal);
    await raceWithSignal(authWriter.close(), options.signal);

    const authReader = authStream.readable.getReader();
    const reply = await readFramedJson(authReader, options.signal);
    void authReader.cancel().catch(() => {});

    if (reply.ok !== true) {
      throw new NodeTunnelError(
        typeof reply.code === "string" ? reply.code : "bridge_rejected",
        typeof reply.message === "string"
          ? reply.message
          : "Local WebTransport bridge rejected connection",
      );
    }
    const targetEndpointId =
      typeof reply.targetEndpointId === "string" ? reply.targetEndpointId : "";
    if (targetEndpointId !== options.expectedTargetEndpointId) {
      throw new NodeTunnelError(
        "endpoint_mismatch",
        "Local WebTransport bridge connected to an unexpected endpoint",
      );
    }

    const info: BridgeConnectInfo = {
      targetEndpointId,
      path: typeof reply.path === "string" ? reply.path : "unknown",
      remoteAddr:
        typeof reply.remoteAddr === "string" ? reply.remoteAddr : null,
      rttMs: typeof reply.rttMs === "number" ? reply.rttMs : null,
    };

    let ended = false;
    let activeStreams = 0;
    let resolveClosed!: (reason: string) => void;
    const closed = new Promise<string>((resolve) => {
      resolveClosed = resolve;
    });
    const finishClosed = (reason: string) => {
      if (ended) return;
      ended = true;
      resolveClosed(reason);
    };

    void transport.closed.then(
      () => {
        finishClosed("WebTransport bridge closed");
      },
      () => {
        finishClosed("WebTransport bridge disconnected");
      },
    );

    if (options.onDatagram && transport.datagrams) {
      const dgReader = transport.datagrams.readable.getReader();
      const onDatagram = options.onDatagram;
      const pumpDatagrams = async () => {
        while (!ended) {
          const next = await dgReader.read();
          if (next.done) break;
          onDatagram(next.value);
        }
      };
      void pumpDatagrams().catch(() => {
        // datagram pump stops on transport close
      });
    }

    const sendDatagram = async (payload: Uint8Array): Promise<void> => {
      if (!transport.datagrams) {
        throw new NodeTunnelError(
          "unsupported",
          "WebTransport datagrams unavailable",
        );
      }
      const writer = transport.datagrams.writable.getWriter();
      try {
        await writer.write(payload);
      } finally {
        writer.releaseLock();
      }
    };

    const link: NativeTunnelLink = {
      closed,
      get streamCount() {
        return activeStreams;
      },
      close(reason) {
        if (ended) return;
        finishClosed(reason);
        try {
          transport.close({ closeCode: 0, reason: reason.slice(0, 128) });
        } catch {
          // ignore close errors
        }
      },
      async open() {
        if (ended) {
          throw new NodeTunnelError(
            "internal",
            "WebTransport bridge is closed",
          );
        }
        const bi = await transport.createBidirectionalStream();
        activeStreams += 1;
        let streamClosed = false;
        const closeListeners: (() => void)[] = [];
        const markClosed = () => {
          if (streamClosed) return;
          streamClosed = true;
          activeStreams = Math.max(0, activeStreams - 1);
          for (const listener of closeListeners.splice(0)) {
            listener();
          }
        };
        return new ByteStreamChannel({
          readable: bi.readable,
          writable: bi.writable,
          abort(error) {
            markClosed();
            void bi.readable.cancel(error).catch(() => {});
            void bi.writable.abort(error).catch(() => {});
          },
          onClose(callback) {
            if (streamClosed) {
              callback();
            } else {
              closeListeners.push(callback);
            }
          },
        });
      },
    };

    return { link, info, sendDatagram };
  } catch (error) {
    try {
      transport.close({ closeCode: 0, reason: "setup failed" });
    } catch {
      // ignore close errors
    }
    throw error;
  } finally {
    options.signal.removeEventListener("abort", abortDuringSetup);
  }
}
