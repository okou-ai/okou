/**
 * Client for the Okou node tunnel (docs/node-tunnel-protocol.md). Works in
 * browsers and Node: it only uses WebSocket, Web Streams, and TextEncoder.
 * Session types and errors live in `./session`, HTTP requests in `./http`,
 * and commands in `./exec`.
 */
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
}

const DEFAULT_LOOPBACK_CONNECT_TIMEOUT_MS = 150;

/** Opens a session over `ws://127.0.0.1:<port>/v1/tunnel` and checks the node ID. */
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
  url.searchParams.set("sub", grant.sub);
  url.searchParams.set("port", String(grant.port));
  url.searchParams.set("exp", String(grant.exp));
  url.searchParams.set("sig", grant.clientSig);
  return url.toString();
}

/** Opens a session through the pipe relay once the woken node pairs. */
export async function openRelayTunnel(options: {
  readonly grant: NodeTunnelPipeGrant;
  readonly ticket: string;
  readonly expectedNodeId: string;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
  readonly relay?: RelayLinkOptions;
}): Promise<NodeTunnelSession> {
  const link = await RelayLink.open(
    buildRelayClientUrl(options.grant),
    options.signal,
    options.relay,
  );
  return startTunnelSession(link, options);
}
