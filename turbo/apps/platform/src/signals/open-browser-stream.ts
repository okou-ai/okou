import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type { InteractiveAccess } from "@okouai/core/node-tunnel/browser";
import { command } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { acquireControl$, ControlRefused } from "./node-tunnel-transport.ts";

export const openBrowserStream$ = command(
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
    const { session, release } = lease;
    const api = get(apiClient$)(nodeTunnelContract);
    async function open() {
      const body = {
        connectionId,
        operation,
        sessionId: session.welcome.sessionId,
      };
      const fetchOptions = { signal };
      const response = session.welcome.streamGrants
        ? await accept(
            api.authorizeStream({ body, fetchOptions }),
            [200, 400, 403, 404, 409, 503],
            signal,
            { showErrorToast: false },
          )
        : await accept(
            api.pairStream({
              body: { ...body, transport: "iroh" },
              fetchOptions,
            }),
            [200, 400, 403, 404, 409, 503],
            signal,
            { showErrorToast: false },
          );
      signal.throwIfAborted();
      if (response.status !== 200) {
        return response;
      }
      const grant = response.body;
      const target = operation === "terminal" ? "svc:terminal" : "svc:screen";
      const stream = await session.openStream(target, {
        signal,
        ...("ticket" in grant
          ? { authorization: { ticket: grant.ticket } }
          : { pairId: grant.pairId }),
      });
      const access: InteractiveAccess =
        "ticket" in grant
          ? { kind: "quic", id: grant.id }
          : { kind: "paired", key: grant.pairingKey };
      return {
        status: 200 as const,
        body: {
          access,
          session,
          stream,
          ensureFresh: lease.ensureFresh,
          close() {
            stream.reset("cancelled", "Interactive stream closed");
            release();
          },
        },
      };
    }
    const [result] = await Promise.allSettled([open()]);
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
