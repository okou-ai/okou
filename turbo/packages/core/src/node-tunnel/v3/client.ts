import type { NodeTunnelV3ConnectResponse } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  NodeTunnelError,
  startTunnelSession,
  type NativeTunnelLink,
  type NodeTunnelClientInfo,
  type NodeTunnelSession,
} from "../session";

export type TunnelV3TransportKind = "pure-browser-iroh" | "local-iroh";

export interface PureBrowserIrohDialParams {
  readonly target: NodeTunnelV3ConnectResponse["target"];
  readonly ticket: string;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
}

/**
 * Pluggable pure-browser `iroh-wasm` dialer hook. Keeps the core TypeScript
 * package free of a Rust/WASM build step while connecting browsers end-to-end
 * over QUIC-in-WebSocket through `*.relay.okou.site`.
 */
export type PureBrowserIrohDialer = (
  params: PureBrowserIrohDialParams,
) => Promise<{
  readonly link: NativeTunnelLink;
}>;

export interface ConnectNodeTunnelV3Options {
  readonly connect: NodeTunnelV3ConnectResponse;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
  readonly loopback?:
    | { dial(connect: NodeTunnelV3ConnectResponse): Promise<NativeTunnelLink> }
    | undefined;
  readonly pureBrowserDialer?: PureBrowserIrohDialer;
}

export interface NodeTunnelV3SessionResult {
  readonly session: NodeTunnelSession;
  readonly transport: TunnelV3TransportKind;
}

/**
 * Connects a browser session to a Tunnel v3 host via the configured
 * local bridge or `iroh-wasm` dialer and validates the target's `EndpointId`.
 *
 * Strictly fail-closed: zero silent V3 -> V2 fallback.
 */
export async function connectNodeTunnelV3(
  options: ConnectNodeTunnelV3Options,
): Promise<NodeTunnelV3SessionResult> {
  options.signal.throwIfAborted();
  const { connect, client, signal, pureBrowserDialer } = options;
  let link: NativeTunnelLink;
  if (options.loopback) {
    link = await options.loopback.dial(connect);
  } else if (pureBrowserDialer) {
    ({ link } = await pureBrowserDialer({
      target: connect.target,
      ticket: connect.ticket,
      client,
      signal,
    }));
  } else {
    throw new NodeTunnelError("no_v3_transport", "No V3 dialer configured");
  }
  const session = await startTunnelSession(link, {
    ticket: connect.ticket,
    client,
    expectedNodeId: connect.target.nodeId,
    expectedEndpointId: connect.target.endpointId,
    signal,
  });
  return {
    session,
    transport: options.loopback ? "local-iroh" : "pure-browser-iroh",
  };
}
