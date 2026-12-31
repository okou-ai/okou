import {
  NodeControlClosedError,
  NodeTunnelError,
  type NativeTunnelLink,
  type IrohNetworkStats,
  type NodeTunnelSession,
} from "@okouai/core/node-tunnel/session";
import {
  connectNodeTunnelV3,
  type ConnectNodeTunnelV3Options,
  type PureBrowserIrohDialParams,
  type PureBrowserIrohDialer,
} from "@okouai/core/node-tunnel/v3/client";
import {
  ByteStreamChannel,
  type ByteDuplexStream,
} from "@okouai/core/node-tunnel/v3/mux";
import initWasm, {
  connectIrohTunnel,
  type WasmIrohBiStream,
  type WasmIrohConnection,
} from "../dist/okou_tunnel_wasm.js";

const DEFAULT_READ_CHUNK_BYTES = 64 * 1024;
const BLOCKED_RELAY_SUFFIXES = [
  "iroh.link",
  "iroh.network",
  "n0.computer",
  "n0.network",
] as const;

export interface WasmBiStreamLike {
  readChunk(maxBytes: number): Promise<Uint8Array | undefined>;
  writeBytes(chunk: Uint8Array): Promise<void>;
  finishWrite(): Promise<void>;
  reset(code: number): Promise<void>;
}

export interface WasmConnectionLike {
  networkStats(): IrohNetworkStats & { free(): void };
  remoteEndpointId(): string;
  openBiStream(): Promise<WasmBiStreamLike>;
  waitClosed(): Promise<string>;
  close(reason: string): Promise<void>;
}

export interface CreateIrohWasmDialerOptions {
  /** Override compressed WASM asset URL (defaults to bundled `.wasm.gz`). */
  readonly wasmUrl?: string | URL;
  /** Injectable initializer for tests. */
  readonly loadWasm?: () => Promise<void>;
  /** Injectable WASM dial function for tests. */
  readonly connectFn?: (
    endpointIdHex: string,
    relayUrls: string[],
    relayAuthToken?: string,
  ) => Promise<WasmConnectionLike>;
}

function hostMatchesDomain(host: string, domain: string): boolean {
  return host === domain || host.endsWith(`.${domain}`);
}

function isBlockedRelayHost(host: string): boolean {
  const lower = host.toLowerCase().replace(/\.$/u, "");
  return BLOCKED_RELAY_SUFFIXES.some((suffix) => {
    return hostMatchesDomain(lower, suffix);
  });
}

/**
 * Validates and normalizes an API-delivered `iroh-relay` URL against the
 * browser client invariants before passing it to the WASM module:
 * - Strictly requires `https://` (no plaintext HTTP in browser builds).
 * - Unconditionally rejects public n0/iroh relay domains.
 * - Rejects embedded credentials (userinfo), non-root paths, queries, and fragments.
 * - Domain allowlisting is owned exclusively by the authenticated Okou API.
 */
export function validateBrowserIrohRelayUrl(raw: string): string {
  let parsed: URL;
  try {
    parsed = new URL(raw.trim());
  } catch {
    throw new NodeTunnelError(
      "invalid_relay_url",
      `Invalid iroh relay URL: ${raw}`,
    );
  }
  if (parsed.username || parsed.password) {
    throw new NodeTunnelError(
      "invalid_relay_url",
      "Relay URL must not include credentials",
    );
  }
  if (parsed.search || parsed.hash) {
    throw new NodeTunnelError(
      "invalid_relay_url",
      "Relay URL must not include query or fragment",
    );
  }
  if (parsed.pathname !== "" && parsed.pathname !== "/") {
    throw new NodeTunnelError(
      "invalid_relay_url",
      "Relay URL must not include a non-root path",
    );
  }
  const host = parsed.hostname.toLowerCase().replace(/\.$/u, "");
  if (!host) {
    throw new NodeTunnelError(
      "invalid_relay_url",
      `Invalid iroh relay URL missing host: ${raw}`,
    );
  }
  if (isBlockedRelayHost(host)) {
    throw new NodeTunnelError(
      "invalid_relay_url",
      `Public n0 relay host is forbidden: ${parsed.hostname}`,
    );
  }
  if (parsed.protocol !== "https:") {
    throw new NodeTunnelError(
      "invalid_relay_url",
      `Unsupported iroh relay scheme: ${parsed.protocol}`,
    );
  }
  return parsed.origin;
}

async function decodeWasmPayload(raw: Uint8Array): Promise<Uint8Array> {
  // WebAssembly binary magic header: \0asm
  if (
    raw.byteLength >= 4 &&
    raw[0] === 0x00 &&
    raw[1] === 0x61 &&
    raw[2] === 0x73 &&
    raw[3] === 0x6d
  ) {
    return raw;
  }
  // Gzip magic header: 0x1f 0x8b
  if (raw.byteLength >= 2 && raw[0] === 0x1f && raw[1] === 0x8b) {
    if (typeof DecompressionStream !== "function") {
      throw new NodeTunnelError(
        "wasm_unsupported",
        "Browser does not support DecompressionStream for Tunnel v3 WASM",
      );
    }
    const stream = new Blob([Uint8Array.from(raw)])
      .stream()
      .pipeThrough(new DecompressionStream("gzip"));
    const decompressed = new Uint8Array(
      await new Response(stream).arrayBuffer(),
    );
    if (
      decompressed.byteLength < 4 ||
      decompressed[0] !== 0x00 ||
      decompressed[1] !== 0x61 ||
      decompressed[2] !== 0x73 ||
      decompressed[3] !== 0x6d
    ) {
      throw new NodeTunnelError(
        "wasm_corrupt",
        "Decompressed Tunnel v3 WASM has an invalid header",
      );
    }
    return decompressed;
  }
  throw new NodeTunnelError(
    "wasm_corrupt",
    "Tunnel v3 WASM payload is neither raw WebAssembly nor gzip",
  );
}

let defaultWasmInit: Promise<void> | null = null;

async function loadBundledWasm(wasmUrl?: string | URL): Promise<void> {
  const targetUrl =
    wasmUrl ?? new URL("../dist/okou_tunnel_wasm_bg.wasm.gz", import.meta.url);
  const response = await fetch(targetUrl);
  if (!response.ok) {
    throw new NodeTunnelError(
      "wasm_load_failed",
      `Failed to load Tunnel v3 WASM (${response.status})`,
    );
  }
  const bytes = new Uint8Array(await response.arrayBuffer());
  const wasmBytes = await decodeWasmPayload(bytes);
  await initWasm({ module_or_path: wasmBytes });
}

function ensureBundledWasm(wasmUrl?: string | URL): Promise<void> {
  if (wasmUrl !== undefined) {
    return loadBundledWasm(wasmUrl);
  }
  if (!defaultWasmInit) {
    defaultWasmInit = loadBundledWasm().catch((error: unknown) => {
      defaultWasmInit = null;
      throw error;
    });
  }
  return defaultWasmInit;
}

function raceWithAbort<T>(
  promise: Promise<T>,
  signal: AbortSignal,
  disposeLate?: (value: T) => void,
): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    const onAbort = () => {
      reject(
        signal.reason instanceof Error
          ? signal.reason
          : new NodeTunnelError("cancelled", "Aborted"),
      );
    };
    signal.addEventListener("abort", onAbort, { once: true });
    // The operation itself can synchronously abort before we subscribe.
    if (signal.aborted) onAbort();
    promise.then(
      (value) => {
        signal.removeEventListener("abort", onAbort);
        if (signal.aborted) {
          disposeLate?.(value);
          return;
        }
        resolve(value);
      },
      (error: unknown) => {
        signal.removeEventListener("abort", onAbort);
        reject(error);
      },
    );
  });
}

function closeAborted(conn: WasmConnectionLike): void {
  void conn.close("aborted").catch(() => {
    // The transport may already have closed.
  });
}

function wrapBiStream(
  bi: WasmBiStreamLike,
  onClosed: () => void,
): ByteDuplexStream {
  let closed = false;
  let readFinished = false;
  let writeFinished = false;
  let resetCause: unknown;
  let input!: ReadableStreamDefaultController<Uint8Array>;
  const closeListeners: (() => void)[] = [];
  const notifyClosed = () => {
    if (closed) return;
    closed = true;
    onClosed();
    for (const listener of closeListeners.splice(0)) {
      listener();
    }
  };
  const abortStream = () => {
    if (closed) return;
    notifyClosed();
    void bi.reset(0).catch(() => {
      // ignore stream already reset/closed
    });
  };
  const failStream = (error: unknown) => {
    // Either half can fail first while OPEN and the request overlap.
    // Only replace errors caused by our own reset of the other half.
    if (!closed) {
      resetCause = error;
      abortStream();
    } else if (
      resetCause !== undefined &&
      (error === "iroh-wasm stream read error: local_reset" ||
        error === "iroh-wasm stream write error: local_reset" ||
        error === "iroh-wasm stream write error: closed_stream")
    ) {
      return resetCause;
    }
    return error;
  };

  const readable = new ReadableStream<Uint8Array>({
    start(controller) {
      input = controller;
    },
    async pull(controller) {
      // A failed write can reset the receive half between fragments of OPEN.
      // Reading the removed half would turn the failure into a clean EOF.
      if (resetCause !== undefined) {
        readFinished = true;
        controller.error(resetCause);
        return;
      }
      try {
        const chunk = await bi.readChunk(DEFAULT_READ_CHUNK_BYTES);
        if (readFinished) return;
        if (chunk === undefined) {
          readFinished = true;
          if (writeFinished) notifyClosed();
          controller.close();
          return;
        }
        controller.enqueue(chunk);
      } catch (error) {
        if (!readFinished) controller.error(failStream(error));
      }
    },
    cancel() {
      abortStream();
    },
  });

  const writable = new WritableStream<Uint8Array>({
    async write(chunk) {
      try {
        await bi.writeBytes(chunk);
      } catch (error) {
        throw failStream(error);
      }
    },
    async close() {
      try {
        await bi.finishWrite();
      } catch (error) {
        abortStream();
        throw error;
      }
      writeFinished = true;
      if (readFinished) notifyClosed();
    },
    abort() {
      abortStream();
    },
  });

  return {
    readable,
    writable,
    readAhead: {
      get end() {
        return resetCause ?? (readFinished ? null : undefined);
      },
      finish(error) {
        if (closed) return;
        resetCause = error;
        // A settled readChunk can still have its enqueue microtask pending.
        // Drain it before closing the queue, without waiting for a blocked read.
        queueMicrotask(() => {
          if (closed || readFinished) return;
          readFinished = true;
          input.close();
        });
      },
    },
    abort() {
      abortStream();
    },
    onClose(callback) {
      if (closed) {
        callback();
        return;
      }
      closeListeners.push(callback);
    },
  };
}

function wrapConnection(
  conn: WasmConnectionLike,
  expectedEndpointId: string,
): {
  readonly link: NativeTunnelLink;
} {
  const actualEndpointId = conn.remoteEndpointId().toLowerCase();
  if (actualEndpointId !== expectedEndpointId.toLowerCase()) {
    void conn.close("endpoint_mismatch").catch(() => {
      // ignore cleanup error
    });
    throw new NodeTunnelError(
      "endpoint_mismatch",
      `Expected iroh peer ${expectedEndpointId}, got ${actualEndpointId}`,
    );
  }

  let activeStreams = 0;
  const closed = conn.waitClosed().catch((error: unknown) => {
    return error instanceof Error ? error.message : String(error);
  });

  const link: NativeTunnelLink = {
    closed,
    networkStats() {
      const snapshot = conn.networkStats();
      try {
        const { direct, rttMs, homeRelay, pathRelay } = snapshot;
        return { direct, rttMs, homeRelay, pathRelay };
      } finally {
        snapshot.free();
      }
    },
    get streamCount() {
      return activeStreams;
    },
    async open() {
      const bi = await conn.openBiStream();
      activeStreams += 1;
      let decremented = false;
      const duplex = wrapBiStream(bi, () => {
        if (!decremented) {
          decremented = true;
          activeStreams = Math.max(0, activeStreams - 1);
        }
      });
      return new ByteStreamChannel(duplex);
    },
    close(reason?: string) {
      void conn.close(reason ?? "closed").catch(() => {
        // ignore double-close
      });
    },
  };

  return { link };
}

/**
 * Creates the Path 2 pure-browser `iroh-wasm` dialer for `connectNodeTunnelV3`.
 *
 * Loads the compressed `okou_tunnel_wasm_bg.wasm.gz` bundle lazily on first
 * invocation, enforces the self-hosted Okou relay URL policy (zero public n0
 * relays, zero PKARR/DHT), and exposes native QUIC bidirectional streams as
 * `NativeTunnelLink` channels.
 */
export function createIrohWasmDialer(
  options: CreateIrohWasmDialerOptions = {},
): PureBrowserIrohDialer {
  const load =
    options.loadWasm ??
    (() => {
      return ensureBundledWasm(options.wasmUrl);
    });
  const dial =
    options.connectFn ??
    ((
      endpointIdHex: string,
      relayUrls: string[],
      relayAuthToken?: string,
    ): Promise<WasmIrohConnection> => {
      return connectIrohTunnel(endpointIdHex, relayUrls, relayAuthToken);
    });

  return async (params: PureBrowserIrohDialParams) => {
    params.signal.throwIfAborted();
    const relayUrls = [
      ...new Set(
        params.target.relayUrls.map((url) => {
          return validateBrowserIrohRelayUrl(url);
        }),
      ),
    ];
    if (relayUrls.length === 0) {
      throw new NodeTunnelError(
        "no_relay_url",
        "Pure-browser iroh-wasm requires at least one validated Okou relay URL",
      );
    }

    await raceWithAbort(load(), params.signal);
    params.signal.throwIfAborted();

    const conn = await raceWithAbort(
      dial(params.target.endpointId, relayUrls, params.target.relayToken),
      params.signal,
      closeAborted,
    );
    if (params.signal.aborted) {
      closeAborted(conn);
      params.signal.throwIfAborted();
    }
    return wrapConnection(conn, params.target.endpointId);
  };
}

/** Keep transport failures separate from publication changes during the control hello. */
export async function tryConnectBrowserSession(
  options: Omit<ConnectNodeTunnelV3Options, "loopback">,
): Promise<
  | NodeTunnelSession
  | "timed-out"
  | "peer-refused"
  | "node_shutdown"
  | "publication_withdrawn"
  | "publication_stale"
  | "publication_unavailable"
> {
  try {
    return (await connectNodeTunnelV3(options)).session;
  } catch (error) {
    options.signal.throwIfAborted();
    // connectIrohTunnel rejects with a JS string. Keep peer and handshake errors distinct.
    if (error === "iroh-wasm QUIC connect failed: timed out") {
      return "timed-out";
    }
    if (
      error ===
      "iroh-wasm QUIC connect failed: aborted by peer: the server refused to accept a new connection"
    ) {
      return "peer-refused";
    }
    if (error instanceof NodeControlClosedError) return error.code;
    if (
      error instanceof NodeTunnelError &&
      (error.code === "publication_stale" ||
        error.code === "publication_unavailable")
    ) {
      return error.code;
    }
    throw error;
  }
}

export type { WasmIrohBiStream, WasmIrohConnection };
