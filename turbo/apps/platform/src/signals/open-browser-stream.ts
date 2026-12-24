import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { command } from "ccstate";
import { accept } from "../lib/accept.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { recordComputerAccess$ } from "./remote-device-directory.ts";
import { apiClient$ } from "./api-client.ts";
import { acquireControl$, ControlRefused } from "./node-tunnel-transport.ts";

export const openBrowserStream$ = command(
  async (
    { get, set },
    connectionId: string,
    operation: "terminal" | "desktop",
    signal: AbortSignal,
  ) => {
    const identity = get(authenticatedSessionKey$);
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
      if (!session.welcome.streamGrants) {
        throw new Error("Interactive streams require a Control grant");
      }
      const response = await accept(
        api.authorizeStream({ body, fetchOptions }),
        [200, 400, 403, 404, 409, 503],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (response.status !== 200) {
        return response;
      }
      set(recordComputerAccess$, identity, connectionId);
      const grant = response.body;
      const target = operation === "terminal" ? "svc:terminal" : "svc:screen";
      const stream = await session.openStream(target, {
        signal,
        authorization: { ticket: grant.ticket },
      });
      return {
        status: 200 as const,
        body: {
          grantId: grant.id,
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
