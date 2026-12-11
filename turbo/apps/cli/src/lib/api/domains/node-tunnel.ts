import {
  nodeTunnelContract,
  type NodeTunnelPipeGrant,
  type NodeTunnelService,
  type NodeTunnelTicket,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  ApiRequestError,
  getBaseUrl,
  handleError,
} from "../core/client-factory";
import { getActiveToken } from "../config";
import { cliClientHeaderApi } from "../client-headers";

async function getNodeTunnelClient() {
  const baseUrl = (await getBaseUrl()).replace(/\/$/, "");
  const token = await getActiveToken();
  if (!token) {
    throw new ApiRequestError("Not authenticated", "UNAUTHORIZED", 401);
  }
  return initClient(nodeTunnelContract, {
    baseUrl,
    baseHeaders: { Authorization: `Bearer ${token}` },
    jsonQuery: false as const,
    api: cliClientHeaderApi,
  });
}

/**
 * Issues a node ticket, or returns null when the device runs a Desktop or
 * Gateway release without the node tunnel.
 */
export async function createNodeTunnelTicket(body: {
  readonly connectionId: string;
  readonly services: NodeTunnelService[];
}): Promise<NodeTunnelTicket | null> {
  const client = await getNodeTunnelClient();
  const result = await client.createTicket({ body });
  if (result.status === 200) return result.body;
  // N2: remove — pre-node Desktop/Gateway releases use the legacy pipe modes.
  if (
    result.status === 409 &&
    result.body.error.code === "NODE_TUNNEL_UNSUPPORTED"
  ) {
    return null;
  }
  handleError(result, "Failed to authorize the device tunnel");
}

export async function createNodeTunnelPipe(body: {
  readonly connectionId: string;
}): Promise<NodeTunnelPipeGrant> {
  const client = await getNodeTunnelClient();
  const result = await client.createPipe({ body });
  if (result.status === 200) return result.body;
  handleError(result, "Failed to authorize the device tunnel relay");
}
