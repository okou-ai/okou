import { runWebhookContract } from "@okouai/api-contracts/contracts/webhooks";
import type { infer as Infer } from "zod";
import { runActivitySchema } from "@okouai/api-contracts/validators/run-diagnostics";
import {
  nodeTunnelContract,
  threadNodeContract,
  threadNodeConnectSchema,
  type NodeTunnelService,
  type NodeTunnelV3ConnectResponse,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  ApiRequestError,
  getBaseUrl,
  handleError,
} from "../core/client-factory";
import { getActiveToken } from "../config";
import { cliClientHeaderApi } from "../client-headers";

async function clientConfig() {
  const baseUrl = (await getBaseUrl()).replace(/\/$/, "");
  const token = await getActiveToken();
  if (!token) {
    throw new ApiRequestError("Not authenticated", "UNAUTHORIZED", 401);
  }
  return {
    baseUrl,
    baseHeaders: { Authorization: `Bearer ${token}` },
    jsonQuery: false as const,
    api: cliClientHeaderApi,
  };
}

async function getNodeTunnelClient() {
  return initClient(nodeTunnelContract, await clientConfig());
}

export async function connectNodeTunnelV3(
  body: {
    readonly connectionId: string;
    readonly services: NodeTunnelService[];
  },
  service: "control" | "network",
  renewEndpoint?: string,
): Promise<NodeTunnelV3ConnectResponse> {
  const client = await getNodeTunnelClient();
  const result = await client.connectV3({
    body,
    query: { service, renewEndpoint },
  });
  if (result.status === 200) return result.body;
  handleError(result, "Failed to authorize the device v3 tunnel");
}

export async function connectThreadNode(threadId: string, target: string) {
  const client = initClient(threadNodeContract, await clientConfig());
  const result = await client.connectV3({
    query: { service: "sandbox" },
    body: threadNodeConnectSchema.parse({ threadId, target }),
  });
  if (result.status !== 200)
    handleError(result, "Could not open the Thread service");
  if (result.body.target.nodeId !== threadId)
    throw new Error("Unexpected Thread node");
  return result.body;
}

export async function claimSandboxTarget(
  runId: string,
  target: number | "svc:agent",
) {
  const client = await getNodeTunnelClient();
  const result =
    target === "svc:agent"
      ? await client.openAgentContext({ body: { runId } })
      : await client.openSandboxPort({ body: { runId, port: target } });
  if (result.status === 200) return result.body;
  handleError(result, "Could not open the published Sandbox service");
}

export async function updateRunActivity(
  body: Infer<typeof runWebhookContract.activity.body>,
  signal: AbortSignal,
) {
  const client = initClient(
    { activity: runWebhookContract.activity },
    await clientConfig(),
  );
  signal.throwIfAborted();
  const result = await client.activity({
    body,
    fetchOptions: { signal },
  });
  if (result.status === 200) {
    return runActivitySchema.nullable().parse(result.body.activity);
  }
  handleError(result, "Could not refresh run activity");
}
