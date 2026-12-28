import { nodeTunnelFetch } from "./http";
import type { NodeTunnelSession } from "./session";
import { LocalBridgeResponseError } from "./v3/loopback";

// The resource socket needs its own bridge acknowledgement even when
// the control session is already authenticated.
export async function openResourceStream(
  session: NodeTunnelSession,
  signal: AbortSignal,
) {
  try {
    const response = await nodeTunnelFetch(session, "svc:resources", {
      method: "GET",
      path: "/v1/resources",
      headers: { Accept: "text/event-stream" },
      signal,
    });
    return response.status === 200 ? response.body : null;
  } catch (error) {
    signal.throwIfAborted();
    if (error instanceof LocalBridgeResponseError) return error;
    throw error;
  }
}
