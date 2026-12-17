import type {
  NodeTunnelV3ConnectResponse,
  NodeTunnelV3LocalBridgeCandidate,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { verifyBridgeDescriptor } from "./crypto";
import {
  openWebTransportBridgeLink,
  type BridgeConnectInfo,
  type WebTransportConstructor,
} from "./bridge-wt";
import {
  openWebSocketBridgeLink,
  type WebSocketConstructor,
} from "./bridge-ws";
import {
  NodeTunnelError,
  startTunnelSession,
  type NativeTunnelLink,
  type NodeTunnelClientInfo,
  type NodeTunnelSession,
} from "../session";

export const PREFERRED_BRIDGE_STORAGE_KEY =
  "okou.tunnel.v3.preferredBridgeHostId";
const DEFAULT_BRIDGE_PROBE_BUDGET_MS = 1500;

export type TunnelV3TransportKind =
  "local-bridge-wt" | "local-bridge-ws" | "pure-browser-iroh";

export interface PureBrowserIrohDialParams {
  readonly target: NodeTunnelV3ConnectResponse["target"];
  readonly ticket: string;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
  /** Optional 32-byte hex Ed25519 seed whose public EndpointId was admitted on the relay. */
  readonly clientIdentitySeedHex?: string;
}

/**
 * Pluggable pure-browser `iroh` dialer hook (Path 2 when no local `127.0.0.1`
 * bridge is reachable). Keeps the core TypeScript package free of a Rust/WASM
 * build step while allowing an optional WASM or native browser dialer bundle.
 */
export type PureBrowserIrohDialer = (
  params: PureBrowserIrohDialParams,
) => Promise<{
  readonly link: NativeTunnelLink;
  readonly sendDatagram?: (payload: Uint8Array) => void | Promise<void>;
}>;

export interface ConnectNodeTunnelV3Options {
  readonly connect: NodeTunnelV3ConnectResponse;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
  readonly preferWebTransport?: boolean;
  readonly bridgeProbeBudgetMs?: number;
  readonly pureBrowserDialer?: PureBrowserIrohDialer;
  /** Optional 32-byte hex Ed25519 seed matching `clientEndpointId` sent to the API. */
  readonly clientIdentitySeedHex?: string;
  readonly storage?: Pick<Storage, "getItem" | "setItem" | "removeItem"> | null;
  readonly origin?: string;
  readonly nowSeconds?: () => number;
  readonly WebTransportImpl?: WebTransportConstructor;
  readonly WebSocketImpl?: WebSocketConstructor;
  readonly onDatagram?: (payload: Uint8Array) => void;
}

export interface NodeTunnelV3SessionResult {
  readonly session: NodeTunnelSession;
  readonly transport: TunnelV3TransportKind;
  readonly bridgeHostId: string | null;
  readonly bridgeInfo: BridgeConnectInfo | null;
  readonly sendDatagram?: (payload: Uint8Array) => void | Promise<void>;
}

/**
 * Detects Safari (WebKit) where `WebTransport` over `127.0.0.1` with
 * `serverCertificateHashes` is preferred over loopback WebSocket.
 */
export function isSafariBrowser(
  userAgent: string = typeof navigator === "object" ? navigator.userAgent : "",
): boolean {
  return (
    /Safari\//u.test(userAgent) &&
    !/Chrome\/|Chromium\/|CriOS\/|Edg\/|EdgiOS\/|FxiOS\/|OPR\//u.test(userAgent)
  );
}

function defaultStorage(): Pick<
  Storage,
  "getItem" | "setItem" | "removeItem"
> | null {
  try {
    return typeof globalThis.localStorage === "object"
      ? globalThis.localStorage
      : null;
  } catch {
    return null;
  }
}

function readPreferredHostId(
  storage: Pick<Storage, "getItem"> | null,
): string | null {
  try {
    return storage?.getItem(PREFERRED_BRIDGE_STORAGE_KEY) ?? null;
  } catch {
    return null;
  }
}

function savePreferredHostId(
  storage: Pick<Storage, "setItem"> | null,
  hostId: string,
): void {
  try {
    storage?.setItem(PREFERRED_BRIDGE_STORAGE_KEY, hostId);
  } catch {
    // ignore private-mode storage failures
  }
}

function orderCandidates(
  candidates: readonly NodeTunnelV3LocalBridgeCandidate[],
  preferredHostId: string | null,
): NodeTunnelV3LocalBridgeCandidate[] {
  if (!preferredHostId) {
    return [...candidates];
  }
  const preferred: NodeTunnelV3LocalBridgeCandidate[] = [];
  const rest: NodeTunnelV3LocalBridgeCandidate[] = [];
  for (const candidate of candidates) {
    if (candidate.hostId === preferredHostId) {
      preferred.push(candidate);
    } else {
      rest.push(candidate);
    }
  }
  return [...preferred, ...rest];
}

function hasWebTransport(explicit?: WebTransportConstructor): boolean {
  return (
    typeof explicit === "function" ||
    typeof (globalThis as { WebTransport?: unknown }).WebTransport ===
      "function"
  );
}

async function dialBridgeCandidate(
  candidate: NodeTunnelV3LocalBridgeCandidate,
  targetEndpointId: string,
  preferWebTransport: boolean,
  options: ConnectNodeTunnelV3Options,
  signal: AbortSignal,
): Promise<{
  readonly transport: "local-bridge-wt" | "local-bridge-ws";
  readonly link: NativeTunnelLink;
  readonly info: BridgeConnectInfo;
  readonly sendDatagram: (payload: Uint8Array) => void | Promise<void>;
}> {
  const canWt =
    candidate.wtPort > 0 && hasWebTransport(options.WebTransportImpl);
  const canWs = candidate.wsPort > 0;

  if (preferWebTransport && canWt) {
    const wt = await openWebTransportBridgeLink({
      wtPort: candidate.wtPort,
      wtCertSha256: candidate.wtCertSha256,
      bridgeToken: candidate.bridgeToken,
      expectedTargetEndpointId: targetEndpointId,
      signal,
      WebTransportImpl: options.WebTransportImpl,
      onDatagram: options.onDatagram,
    });
    return { transport: "local-bridge-wt", ...wt };
  }

  if (canWs) {
    const ws = await openWebSocketBridgeLink({
      wsPort: candidate.wsPort,
      localEndpointId: candidate.localEndpointId,
      bridgeToken: candidate.bridgeToken,
      expectedTargetEndpointId: targetEndpointId,
      origin: options.origin,
      signal,
      WebSocketImpl: options.WebSocketImpl,
      onDatagram: options.onDatagram,
    });
    return { transport: "local-bridge-ws", ...ws };
  }

  if (canWt) {
    const wt = await openWebTransportBridgeLink({
      wtPort: candidate.wtPort,
      wtCertSha256: candidate.wtCertSha256,
      bridgeToken: candidate.bridgeToken,
      expectedTargetEndpointId: targetEndpointId,
      signal,
      WebTransportImpl: options.WebTransportImpl,
      onDatagram: options.onDatagram,
    });
    return { transport: "local-bridge-wt", ...wt };
  }

  throw new NodeTunnelError(
    "bridge_unavailable",
    "Local bridge candidate has no usable WebTransport or WebSocket port",
  );
}

/**
 * Deterministic 2-path Tunnel v3 browser connector:
 * - Path 1: Verified local `127.0.0.1` `okou-node` bridge (WebTransport with
 *   `serverCertificateHashes` on Safari; Ed25519 challenge-response WebSocket +
 *   9-byte mux on Chrome/Firefox/Edge), strictly bounded by `bridgeProbeBudgetMs`.
 * - Path 2: Optional pluggable pure-browser `iroh` dialer when no local bridge
 *   is reachable.
 *
 * Zero mid-session transport switching and zero silent V3 -> V2 fallback.
 */
export async function connectNodeTunnelV3(
  options: ConnectNodeTunnelV3Options,
): Promise<NodeTunnelV3SessionResult> {
  options.signal.throwIfAborted();
  const { connect, client, signal } = options;
  const nowSec = options.nowSeconds
    ? options.nowSeconds()
    : Math.floor(Date.now() / 1000);
  const storage =
    options.storage === undefined ? defaultStorage() : options.storage;
  const preferWebTransport = options.preferWebTransport ?? isSafariBrowser();

  // Filter out expired or tampered bridge descriptors BEFORE probing 127.0.0.1.
  const ordered = orderCandidates(
    connect.localBridges,
    readPreferredHostId(storage),
  );
  const verifiedCandidates: NodeTunnelV3LocalBridgeCandidate[] = [];
  for (const candidate of ordered) {
    if (candidate.wtCertExp <= nowSec) {
      continue;
    }
    if (await verifyBridgeDescriptor(candidate)) {
      verifiedCandidates.push(candidate);
    }
  }
  signal.throwIfAborted();

  let lastBridgeError: unknown;
  if (verifiedCandidates.length > 0) {
    const budgetMs =
      options.bridgeProbeBudgetMs ?? DEFAULT_BRIDGE_PROBE_BUDGET_MS;
    const probeSignal = AbortSignal.any([
      signal,
      AbortSignal.timeout(budgetMs),
    ]);
    for (const candidate of verifiedCandidates) {
      if (probeSignal.aborted) {
        break;
      }
      try {
        const dialed = await dialBridgeCandidate(
          candidate,
          connect.target.endpointId,
          preferWebTransport,
          options,
          probeSignal,
        );
        const session = await startTunnelSession(dialed.link, {
          ticket: connect.ticket,
          client,
          expectedNodeId: connect.target.nodeId,
          signal,
        });
        if (
          session.welcome.endpointId &&
          session.welcome.endpointId !== connect.target.endpointId
        ) {
          session.close("Endpoint ID mismatch");
          throw new NodeTunnelError(
            "endpoint_mismatch",
            "Target node answered with an unexpected iroh EndpointId",
          );
        }
        savePreferredHostId(storage, candidate.hostId);
        return {
          session,
          transport: dialed.transport,
          bridgeHostId: candidate.hostId,
          bridgeInfo: dialed.info,
          sendDatagram: dialed.sendDatagram,
        };
      } catch (error) {
        signal.throwIfAborted();
        lastBridgeError = error;
      }
    }
  }

  if (options.pureBrowserDialer) {
    const dialed = await options.pureBrowserDialer({
      target: connect.target,
      ticket: connect.ticket,
      client,
      signal,
      ...(options.clientIdentitySeedHex
        ? { clientIdentitySeedHex: options.clientIdentitySeedHex }
        : {}),
    });
    const session = await startTunnelSession(dialed.link, {
      ticket: connect.ticket,
      client,
      expectedNodeId: connect.target.nodeId,
      signal,
    });
    if (
      session.welcome.endpointId &&
      session.welcome.endpointId !== connect.target.endpointId
    ) {
      session.close("Endpoint ID mismatch");
      throw new NodeTunnelError(
        "endpoint_mismatch",
        "Target node answered with an unexpected iroh EndpointId",
      );
    }
    return {
      session,
      transport: "pure-browser-iroh",
      bridgeHostId: null,
      bridgeInfo: null,
      sendDatagram: dialed.sendDatagram,
    };
  }

  if (lastBridgeError instanceof NodeTunnelError) {
    throw lastBridgeError;
  }
  throw new NodeTunnelError(
    "no_v3_transport",
    "No reachable local 127.0.0.1 bridge and no pure-browser iroh dialer configured",
  );
}
