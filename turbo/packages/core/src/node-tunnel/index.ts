/**
 * Client for the Okou node tunnel (docs/node-tunnel-protocol.md). Works in
 * browsers and Node over Yamux and WebSocket.
 * Session types and errors live in `./session`, HTTP requests in `./http`,
 * and commands in `./exec`.
 */
import { raceTunnels } from "./direct";
import { openWebRtcLink, nativePeer, type PeerFactory } from "./webrtc";
import { LoopbackLink, RelayLink, type RelayLinkOptions } from "./links";
import {
  startTunnelSession,
  type NodeTunnelClientInfo,
  type NodeTunnelSession,
} from "./session";

export interface NodeTunnelPipeGrant {
  readonly relayUrl: string;
  readonly pipeId: string;
  readonly sub: string;
  readonly port: number;
  readonly exp: number;
  readonly clientSig: string;
  readonly webRtcToken?: string;
}

const DEFAULT_LOOPBACK_CONNECT_TIMEOUT_MS = 150;

/** Opens a session over `ws://127.0.0.1:<port>/v2/tunnel` and checks the node ID. */
export async function openLoopbackTunnel(options: {
  readonly port: number;
  readonly ticket: string;
  readonly expectedNodeId: string;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
  readonly connectTimeoutMs?: number;
}): Promise<NodeTunnelSession> {
  const link = await LoopbackLink.open(
    options.port,
    options.signal,
    options.connectTimeoutMs ?? DEFAULT_LOOPBACK_CONNECT_TIMEOUT_MS,
  );
  return startTunnelSession(link, options);
}

function isAllowedRelayUrl(url: URL): boolean {
  if (url.protocol === "wss:") return true;
  return (
    url.protocol === "ws:" &&
    (url.hostname === "127.0.0.1" || url.hostname === "localhost")
  );
}

/** Builds the `role=client` relay URL for a tunnel pipe grant. */
export function buildRelayClientUrl(grant: NodeTunnelPipeGrant): string {
  const url = new URL(
    `${grant.relayUrl.replace(/\/+$/, "")}/v1/pipes/${grant.pipeId}`,
  );
  if (!isAllowedRelayUrl(url)) {
    throw new Error(
      "Pipe relay URL must use wss:// (or loopback plain WebSocket)",
    );
  }
  url.searchParams.set("role", "client");
  url.searchParams.set("mode", "tunnel");
  url.searchParams.set("sub", grant.sub);
  url.searchParams.set("port", String(grant.port));
  url.searchParams.set("exp", String(grant.exp));
  url.searchParams.set("sig", grant.clientSig);
  return url.toString();
}

interface RelayTunnelOptions {
  readonly grant: NodeTunnelPipeGrant;
  readonly ticket: string;
  readonly expectedNodeId: string;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
  readonly relay?: RelayLinkOptions;
  readonly createPeer?: PeerFactory;
}

export type RelayDial = (
  options: RelayTunnelOptions,
) => Promise<NodeTunnelSession>;

/** Race the relay and direct clients only when the grant permits a direct link. */
export async function openRelayTunnel(
  options: RelayTunnelOptions & { readonly dial?: RelayDial },
): Promise<NodeTunnelSession> {
  const relay = async (signal: AbortSignal) => {
    if (options.dial) return options.dial({ ...options, signal });
    const link = await RelayLink.open(
      buildRelayClientUrl(options.grant),
      signal,
      options.relay,
    );
    return startTunnelSession(link, { ...options, signal });
  };
  const { pipeId, webRtcToken } = options.grant;
  const createPeer = options.createPeer ?? nativePeer();
  if (!webRtcToken || !createPeer) return relay(options.signal);
  return raceTunnels(
    relay,
    async (parent) => {
      const signal = AbortSignal.any([parent, AbortSignal.timeout(15_000)]);
      const link = await openWebRtcLink(
        createPeer,
        pipeId,
        webRtcToken,
        signal,
      );
      return startTunnelSession(link, { ...options, signal });
    },
    options.signal,
  );
}

/** No window of `openWokenRelayTunnel` saw the node pair and answer. */
export class RelayWakeTimeoutError extends Error {
  constructor(readonly totalMs: number) {
    super(
      `The node did not connect to the relay within ${Math.round(totalMs / 1000)} s`,
    );
    this.name = "RelayWakeTimeoutError";
  }
}

/** Resolves once `ms` have elapsed; rejects when `signal` aborts first. */
export type RelayWindowTimer = (
  ms: number,
  signal: AbortSignal,
) => Promise<void>;

function elapseWithTimer(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise<void>((resolve, reject) => {
    signal.throwIfAborted();
    const onAbort = () => {
      clearTimeout(timer);
      reject(abortError(signal));
    };
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    signal.addEventListener("abort", onAbort, { once: true });
  });
}

function abortError(signal: AbortSignal): Error {
  return signal.reason instanceof Error
    ? signal.reason
    : new Error("Tunnel connection aborted");
}

/**
 * Opens a relay session, waking the node again with a fresh pipe whenever it
 * does not pair and answer within a window. A wake can miss the node: Desktop
 * drops wakes while its node restarts, and no route repeats the wake for a
 * pipe that already exists. Each window therefore asks for a new pipe, which
 * wakes the node again. Any other failure (the pipe request, the relay, or the
 * node's handshake) would repeat, so it ends the open; after the last window
 * the open fails with `RelayWakeTimeoutError`.
 */
export async function openWokenRelayTunnel(options: {
  /** Use the Guest for the relay leg while keeping direct negotiation independent. */
  readonly dial?: RelayDial;
  /** Requests a pipe grant, which wakes the node. A rejection ends the open. */
  readonly requestPipe: (signal: AbortSignal) => Promise<NodeTunnelPipeGrant>;
  /** How long each attempt waits for the node to pair and answer. */
  readonly windowsMs: readonly number[];
  readonly ticket: string;
  readonly expectedNodeId: string;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
  readonly relay?: RelayLinkOptions;
  readonly createPeer?: PeerFactory;
  /** Called before attempt `attempt` (from 2) of `total` wakes the node again. */
  readonly onRewake?: (attempt: number, total: number) => void;
  /** Measures a window; real timers unless the caller keeps its own clock. */
  readonly elapse?: RelayWindowTimer;
}): Promise<NodeTunnelSession> {
  const elapse = options.elapse ?? elapseWithTimer;
  const total = options.windowsMs.length;
  for (const [index, windowMs] of options.windowsMs.entries()) {
    if (index > 0) options.onRewake?.(index + 1, total);
    const grant = await options.requestPipe(options.signal);
    options.signal.throwIfAborted();
    const elapsed = new AbortController();
    const settled = new AbortController();
    const signal = AbortSignal.any([options.signal, elapsed.signal]);
    // The window starts before the relay dial, so it covers pairing and the
    // handshake.
    const window = elapse(
      windowMs,
      AbortSignal.any([signal, settled.signal]),
    ).then(
      () => {
        if (!settled.signal.aborted) {
          elapsed.abort(new Error("The node did not answer this wake in time"));
        }
      },
      () => {
        // The attempt ended first.
      },
    );
    try {
      return await openRelayTunnel({
        ...options,
        grant,
        signal,
      });
    } catch (error) {
      options.signal.throwIfAborted();
      // The window closed this attempt's link; only then is another wake due.
      if (!elapsed.signal.aborted) throw error;
    } finally {
      settled.abort();
      await window;
    }
  }
  throw new RelayWakeTimeoutError(
    options.windowsMs.reduce((sum, windowMs) => {
      return sum + windowMs;
    }, 0),
  );
}
