import {
  NodeTunnelError,
  type NativeTunnelLink,
} from "@okouai/core/node-tunnel/session";
import type {
  PureBrowserIrohDialParams,
  PureBrowserIrohDialer,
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
const DEFAULT_ALLOWED_RELAY_DOMAINS = [
  "relay.okou.ai",
  "relay.okou.site",
] as const;
const BLOCKED_RELAY_SUFFIXES = [
  "iroh.link",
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
  remoteEndpointId(): string;
  openBiStream(): Promise<WasmBiStreamLike>;
  sendDatagram(payload: Uint8Array): void;
  waitClosed(): Promise<string>;
  close(reason: string): Promise<void>;
}

export interface ValidateBrowserIrohRelayOptions {
  /**
   * Extra enterprise self-hosted HTTPS relay origins permitted in addition to
   * default Okou domains (`relay.okou.ai`, `relay.okou.site`). Public n0
   * domains and plaintext HTTP entries are unconditionally ignored/rejected.
   */
  readonly allowedRelayOrigins?: readonly string[];
  /**
   * Permits `http://127.0.0.1:<port>` or `http://[::1]:<port>` loopback relays
   * strictly for local E2E testing. Always `false` in production browsers.
   */
  readonly allowLoopbackHttp?: boolean;
}

export interface CreateIrohWasmDialerOptions {
  /**
   * Extra enterprise self-hosted HTTPS relay origins permitted in addition to
   * default Okou domains (`relay.okou.ai`, `relay.okou.site`).
   */
  readonly allowedRelayOrigins?: readonly string[];
  /**
   * Permits `http://127.0.0.1:<port>` or `http://[::1]:<port>` loopback relays
   * strictly for local E2E testing. Always `false` in production browsers.
   */
  readonly allowLoopbackHttp?: boolean;
  /** Override compressed WASM asset URL (defaults to bundled `.wasm.gz`). */
  readonly wasmUrl?: string | URL;
  /** Injectable initializer for tests. */
  readonly loadWasm?: () => Promise<void>;
  /** Injectable WASM dial function for tests. */
  readonly connectFn?: (
    endpointIdHex: string,
    relayUrls: string[],
    allowedRelayOrigins: string[],
    allowLoopbackHttp: boolean,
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

function isDefaultAllowedRelayHost(host: string): boolean {
  const lower = host.toLowerCase().replace(/\.$/u, "");
  return DEFAULT_ALLOWED_RELAY_DOMAINS.some((domain) => {
    return hostMatchesDomain(lower, domain);
  });
}

function isLoopbackHost(host: string): boolean {
  const lower = host.toLowerCase();
  return lower === "127.0.0.1" || lower === "::1" || lower === "[::1]";
}

function normalizeExtraAllowedRelayOrigins(
  origins: readonly string[] | undefined,
): string[] {
  if (!origins || origins.length === 0) {
    return [];
  }
  const normalized: string[] = [];
  for (const raw of origins) {
    let parsed: URL;
    try {
      parsed = new URL(raw.trim());
    } catch {
      continue;
    }
    if (
      parsed.protocol !== "https:" ||
      parsed.username ||
      parsed.password ||
      parsed.search ||
      parsed.hash ||
      (parsed.pathname !== "" && parsed.pathname !== "/")
    ) {
      continue;
    }
    const host = parsed.hostname.toLowerCase().replace(/\.$/u, "");
    if (!host || isBlockedRelayHost(host)) {
      continue;
    }
    normalized.push(parsed.origin);
  }
  return [...new Set(normalized)];
}

function parseRelayOriginUrl(raw: string): {
  readonly parsed: URL;
  readonly host: string;
} {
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
  return { parsed, host };
}

/**
 * Validates and normalizes a self-hosted Okou `iroh-relay` URL using the
 * unified Okou relay allowlist policy before passing it to the WASM module:
 * - Unconditionally rejects public n0 relays, credentials, non-root paths,
 *   queries, and fragments.
 * - Requires `https://` matching default Okou relay domains (`relay.okou.ai`,
 *   `relay.okou.site`) or an explicitly allowlisted enterprise HTTPS origin.
 * - Permits loopback `http://127.0.0.1:<port>` / `http://[::1]:<port>` ONLY
 *   when `allowLoopbackHttp` is explicitly enabled for local E2E testing.
 */
export function validateBrowserIrohRelayUrl(
  raw: string,
  options: ValidateBrowserIrohRelayOptions | boolean = {},
): string {
  const allowLoopbackHttp =
    typeof options === "boolean"
      ? options
      : (options.allowLoopbackHttp ?? false);
  const allowedOrigins =
    typeof options === "boolean"
      ? []
      : normalizeExtraAllowedRelayOrigins(options.allowedRelayOrigins);
  const { parsed, host } = parseRelayOriginUrl(raw);
  if (
    allowLoopbackHttp &&
    parsed.protocol === "http:" &&
    isLoopbackHost(parsed.hostname) &&
    parsed.port !== ""
  ) {
    return parsed.origin;
  }
  if (parsed.protocol !== "https:") {
    throw new NodeTunnelError(
      "invalid_relay_url",
      `Unsupported iroh relay scheme: ${parsed.protocol}`,
    );
  }
  if (
    isDefaultAllowedRelayHost(host) ||
    allowedOrigins.includes(parsed.origin)
  ) {
    return parsed.origin;
  }
  throw new NodeTunnelError(
    "invalid_relay_url",
    `Relay URL '${raw}' is not in the Okou relay allowlist`,
  );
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

function wrapBiStream(
  bi: WasmBiStreamLike,
  onClosed: () => void,
): ByteDuplexStream {
  let closed = false;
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
    notifyClosed();
    void bi.reset(0).catch(() => {
      // ignore stream already reset/closed
    });
  };

  const readable = new ReadableStream<Uint8Array>({
    async pull(controller) {
      try {
        const chunk = await bi.readChunk(DEFAULT_READ_CHUNK_BYTES);
        if (chunk === undefined) {
          notifyClosed();
          controller.close();
          return;
        }
        controller.enqueue(chunk);
      } catch (error) {
        notifyClosed();
        controller.error(error);
      }
    },
    cancel() {
      abortStream();
    },
  });

  const writable = new WritableStream<Uint8Array>({
    async write(chunk) {
      await bi.writeBytes(chunk);
    },
    async close() {
      await bi.finishWrite();
    },
    abort() {
      abortStream();
    },
  });

  return {
    readable,
    writable,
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
  readonly sendDatagram: (payload: Uint8Array) => void;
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

  return {
    link,
    sendDatagram(payload: Uint8Array) {
      conn.sendDatagram(payload);
    },
  };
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
  const allowLoopbackHttp = options.allowLoopbackHttp ?? false;
  const staticAllowedOrigins = normalizeExtraAllowedRelayOrigins(
    options.allowedRelayOrigins,
  );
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
      allowedRelayOrigins: string[],
      allowLoopback: boolean,
    ): Promise<WasmIrohConnection> => {
      return connectIrohTunnel(
        endpointIdHex,
        relayUrls,
        allowedRelayOrigins,
        allowLoopback,
      );
    });

  return async (params: PureBrowserIrohDialParams) => {
    params.signal.throwIfAborted();
    const allowedRelayOrigins = normalizeExtraAllowedRelayOrigins([
      ...staticAllowedOrigins,
      ...(params.allowedRelayOrigins ?? []),
    ]);
    const relayUrls = [
      ...new Set(
        params.target.relayUrls.map((url) => {
          return validateBrowserIrohRelayUrl(url, {
            allowedRelayOrigins,
            allowLoopbackHttp,
          });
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
      dial(
        params.target.endpointId,
        relayUrls,
        allowedRelayOrigins,
        allowLoopbackHttp,
      ),
      params.signal,
    );
    if (params.signal.aborted) {
      void conn.close("aborted").catch(() => {
        // ignore cleanup error
      });
      params.signal.throwIfAborted();
    }
    return wrapConnection(conn, params.target.endpointId);
  };
}

export type { WasmIrohBiStream, WasmIrohConnection };
