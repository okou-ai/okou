import {
  activityCursorSchema,
  type ActivityCursor,
  type RunActivity,
} from "@okouai/api-contracts/validators/run-diagnostics";
import {
  nodeTunnelContract,
  type NodeTunnelPipeGrant,
  type NodeTunnelService,
  type NodeTunnelTicket,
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

export async function delegateNodePipe(body: {
  readonly connectionId: string;
  readonly services: NodeTunnelService[];
}): Promise<string> {
  const client = await getNodeTunnelClient();
  const result = await client.delegate({ body });
  if (result.status === 200) return result.body.ticket;
  handleError(result, "Failed to delegate node access");
}

export async function createNodeTunnelTicket(
  body: {
    readonly connectionId: string;
    readonly services: NodeTunnelService[];
  },
  service?: "control" | "network",
): Promise<NodeTunnelTicket> {
  const client = await getNodeTunnelClient();
  const result = await client.createTicket({
    body,
    ...(service ? { query: { service } } : {}),
  });
  if (result.status === 200) return result.body;
  handleError(result, "Failed to authorize the device tunnel");
}

export async function connectNodeTunnelV3(
  body: {
    readonly connectionId: string;
    readonly services: NodeTunnelService[];
  },
  service?: "control" | "network",
): Promise<NodeTunnelV3ConnectResponse> {
  const client = await getNodeTunnelClient();
  const result = await client.connectV3({
    body,
    ...(service ? { query: { service } } : {}),
  });
  if (result.status === 200) return result.body;
  handleError(result, "Failed to authorize the device v3 tunnel");
}

export type TryConnectNodeTunnelV3Result =
  | { readonly supported: true; readonly response: NodeTunnelV3ConnectResponse }
  | { readonly supported: false };

/**
 * Probes Tunnel v3 authorization for a host.
 *
 * Returns `{ supported: false }` ONLY when the API explicitly reports
 * `409 HOST_UNSUPPORTED` (V2-only host or Tunnel v3 switch disabled).
 * Any other API error throws immediately so V3 errors never fall back to V2.
 */
export async function tryConnectNodeTunnelV3(
  body: {
    readonly connectionId: string;
    readonly services: NodeTunnelService[];
  },
  service?: "control" | "network",
): Promise<TryConnectNodeTunnelV3Result> {
  const client = await getNodeTunnelClient();
  const result = await client.connectV3({
    body,
    ...(service ? { query: { service } } : {}),
  });
  if (result.status === 200) {
    return { supported: true, response: result.body };
  }
  if (
    result.status === 409 &&
    typeof result.body === "object" &&
    result.body !== null &&
    "error" in result.body &&
    typeof result.body.error === "object" &&
    result.body.error !== null &&
    "code" in result.body.error &&
    result.body.error.code === "HOST_UNSUPPORTED"
  ) {
    return { supported: false };
  }
  handleError(result, "Failed to authorize the device v3 tunnel");
}

export async function createNodeTunnelPipe(
  body: {
    readonly services?: NodeTunnelService[];
    readonly connectionId: string;
  },
  service?: "control" | "network",
): Promise<NodeTunnelPipeGrant> {
  const client = await getNodeTunnelClient();
  const result = await client.createPipe({
    body,
    ...(service ? { query: { service } } : {}),
  });
  if (result.status === 200) return result.body;
  handleError(result, "Failed to authorize the device tunnel relay");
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

export async function saveSandboxActivity(
  body: RunActivity,
  signal: AbortSignal,
) {
  const client = await getNodeTunnelClient();
  signal.throwIfAborted();
  const result = await client.saveSandboxActivity({
    body,
    fetchOptions: { signal },
  });
  if (result.status === 200) return result.body.saved;
  handleError(result, "Could not save run activity");
}

export async function refreshSandboxActivity(
  previous: ActivityCursor | undefined,
  nativePlan: boolean,
  signal: AbortSignal,
) {
  const client = await getNodeTunnelClient();
  signal.throwIfAborted();
  const result = await client.sandboxActivity({
    body: { previous, nativePlan },
    fetchOptions: { signal },
  });
  if (result.status === 200) {
    return (
      result.body.current && activityCursorSchema.parse(result.body.current)
    );
  }
  handleError(result, "Could not refresh live activity");
}
