import type { NodeTunnelV3ConnectResponse } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  NodeTunnelError,
  startTunnelSession,
  type NativeTunnelLink,
  type NodeTunnelClientInfo,
  type NodeTunnelSession,
} from "../session";

export type TunnelV3TransportKind = "pure-browser-iroh";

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
  readonly sendDatagram?: (payload: Uint8Array) => void | Promise<void>;
}>;

export interface ConnectNodeTunnelV3Options {
  readonly connect: NodeTunnelV3ConnectResponse;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
  readonly pureBrowserDialer?: PureBrowserIrohDialer;
}

export interface NodeTunnelV3SessionResult {
  readonly session: NodeTunnelSession;
  readonly transport: TunnelV3TransportKind;
  readonly sendDatagram?: (payload: Uint8Array) => void | Promise<void>;
}

/**
 * Connects a browser session to a Tunnel v3 host via the configured
 * `iroh-wasm` dialer and validates the target's `EndpointId`.
 *
 * Strictly fail-closed: zero silent V3 -> V2 fallback.
 */
export async function connectNodeTunnelV3(
  options: ConnectNodeTunnelV3Options,
): Promise<NodeTunnelV3SessionResult> {
  options.signal.throwIfAborted();
  const { connect, client, signal, pureBrowserDialer } = options;
  if (!pureBrowserDialer) {
    throw new NodeTunnelError(
      "no_v3_transport",
      "No pure-browser iroh dialer configured",
    );
  }
  const dialed = await pureBrowserDialer({
    target: connect.target,
    ticket: connect.ticket,
    client,
    signal,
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
    sendDatagram: dialed.sendDatagram,
  };
}
