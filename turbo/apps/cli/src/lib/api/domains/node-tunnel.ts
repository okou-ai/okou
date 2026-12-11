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
 * Issues a node ticket, or returns null when the legacy pipe must serve the
 * connection: the device runs a Desktop or Gateway release without the node
 * tunnel, or the API predates the tunnel routes.
 */
export async function createNodeTunnelTicket(body: {
  readonly connectionId: string;
  readonly services: NodeTunnelService[];
}): Promise<NodeTunnelTicket | null> {
  const client = await getNodeTunnelClient();
  const result = await client.createTicket({ body });
  if (result.status === 200) return result.body;
  // N2: remove — new CLI -> old API. An API from before this additive route
  // answers 404 while it serves during deployment or after a rollback; the
  // legacy pipe modes still work there. Only the status is read: that
  // response carries no API error object, and the route itself answers 404
  // only to browser sessions. Remove after that API is neither serving nor
  // retained as a production rollback target.
  if (result.status === 404) return null;
  // N2: remove — old Desktop/Gateway -> new CLI. The API answers
  // NODE_TUNNEL_UNSUPPORTED for a host from before the node tunnel, and while
  // the `nodeTunnel` switch is off; both keep the legacy pipe modes. Gates
  // (docs/fallback.md section 7): the switch is on for everyone and removed,
  // and the minimum supported Desktop/Gateway release includes the node tunnel.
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
