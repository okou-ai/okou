import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { command } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { acquireControl$, ControlRefused } from "./node-tunnel-transport.ts";

export const pairBrowserStream$ = command(
  async (
    { get, set },
    connectionId: string,
    operation: "terminal" | "desktop",
    signal: AbortSignal,
  ) => {
    const [control] = await Promise.allSettled([
      set(acquireControl$, connectionId, signal),
    ]);
    signal.throwIfAborted();
    if (control.status === "rejected") {
      if (control.reason instanceof ControlRefused) {
        return control.reason.response;
      }
      throw control.reason;
    }
    const lease = control.value;
    signal.throwIfAborted();
    const { session, direct, release } = lease;
    const pair = async () => {
      const response = await accept(
        get(apiClient$)(nodeTunnelContract).pairStream({
          body: {
            connectionId,
            operation,
            sessionId: session.welcome.sessionId,
            transport: "iroh",
          },
          fetchOptions: { signal },
        }),
        [200, 400, 403, 404, 409, 503],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (response.status !== 200) {
        return response;
      }
      const target = operation === "terminal" ? "svc:terminal" : "svc:screen";
      const stream = await session.openStream(target, {
        signal,
        pairId: response.body.pairId,
      });
      return {
        status: 200 as const,
        body: {
          pairingKey: response.body.pairingKey,
          lifetimeMs: 900_000,
          paired: {
            session,
            stream,
            direct,
            ensureFresh: lease.ensureFresh,
            close() {
              stream.reset("cancelled", "Interactive stream closed");
              release();
            },
          },
        },
      };
    };
    const [result] = await Promise.allSettled([pair()]);
    signal.throwIfAborted();
    if (result.status === "rejected") {
      release();
      throw result.reason;
    }
    if (result.value.status !== 200) {
      release();
    }
    return result.value;
  },
);
