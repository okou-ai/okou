import { nodeTunnelFetch } from "./http";
import type { NodeTunnelSession } from "./session";
import { createNodeSubscription } from "./subscription";
import { LocalBridgeResponseError } from "./v3/loopback";

// The resource socket needs its own bridge acknowledgement even when
// the control session is already authenticated.
export async function openResourceStream(
  session: NodeTunnelSession,
  signal: AbortSignal,
) {
  const service = "svc:resources";
  const subscription = createNodeSubscription(service, signal);
  try {
    const response = await subscription.open(
      nodeTunnelFetch(session, service, {
        method: "GET",
        path: "/v1/resources",
        headers: { Accept: "text/event-stream" },
        signal,
      }),
    );
    return response?.status === 200 ? subscription.read(response.body) : null;
  } catch (error) {
    if (error instanceof LocalBridgeResponseError) return error;
    throw error;
  }
}
