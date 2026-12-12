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

export async function createNodeTunnelTicket(body: {
  readonly connectionId: string;
  readonly services: NodeTunnelService[];
}): Promise<NodeTunnelTicket> {
  const client = await getNodeTunnelClient();
  const result = await client.createTicket({ body });
  if (result.status === 200) return result.body;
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

export async function offerSandbox(
  nodeId: string,
  targets: string[],
  previousPipeId?: string,
) {
  const client = await getNodeTunnelClient();
  const result = await client.offerSandbox({
    body: { nodeId, targets, previousPipeId },
  });
  if (result.status === 200) return result.body;
  handleError(result, "Could not publish Sandbox services");
}
export async function releaseSandbox(nodeId: string) {
  const client = await getNodeTunnelClient();
  const result = await client.releaseSandbox({ body: { nodeId } });
  if (result.status !== 200)
    handleError(result, "Could not release the Sandbox lease");
}
export async function connectSandbox(runId: string, target: string) {
  const client = await getNodeTunnelClient();
  const result = await client.connectSandbox({ body: { runId, target } });
  if (result.status === 200) return result.body;
  handleError(result, "Could not connect to the published Sandbox service");
}
export async function renewSandbox(
  runId: string,
  nodeId: string,
  target: string,
) {
  const client = await getNodeTunnelClient();
  const result = await client.renewSandbox({ body: { runId, nodeId, target } });
  if (result.status === 200) return result.body;
  handleError(result, "Could not renew the Sandbox ticket");
}
