import { resolveCatalogTarget$ } from "./agent-catalog.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { command } from "ccstate";
import { accept } from "../lib/accept.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { recordComputerAccess$ } from "./remote-device-directory.ts";
import { apiClient$ } from "./api-client.ts";
import {
  tryAcquireDedicatedControl$,
  tryAcquireControl$,
  ControlRefused,
} from "./node-tunnel-transport.ts";

export const openBrowserStream$ = command(
  async (
    { get, set },
    connectionId: string,
    operation: "terminal" | "desktop" | "agent",
    signal: AbortSignal,
  ) => {
    const identity = get(authenticatedSessionKey$);
    const target =
      operation === "agent"
        ? await set(resolveCatalogTarget$, connectionId, signal)
        : undefined;
    signal.throwIfAborted();
    if (target === null || (target && target.host !== connectionId)) {
      return {
        status: 409,
        body: {
          error: {
            code: "session_unavailable",
            message: "Session unavailable",
          },
        },
      } as const;
    }
    const control = target
      ? await set(
          tryAcquireDedicatedControl$,
          { id: connectionId, endpoint: target.endpoint },
          signal,
        )
      : await set(tryAcquireControl$, connectionId, signal);
    signal.throwIfAborted();
    if (control.kind === "error") {
      if (control.error instanceof ControlRefused) {
        return control.error.response;
      }
      throw control.error;
    }
    const { lease } = control;
    const { session, release } = lease;
    let handedOff = false;
    async function open() {
      const api = get(apiClient$)(nodeTunnelContract);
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
      const target = operation === "desktop" ? "svc:screen" : "svc:terminal";
      const stream = await session.openStream(target, {
        signal,
        authorization: { ticket: grant.ticket },
      });
      if (signal.aborted) {
        stream.reset("cancelled", "Interactive stream cancelled");
        signal.throwIfAborted();
      }
      handedOff = true;
      return {
        status: 200 as const,
        body: {
          grantId: grant.id,
          session,
          stream,
          ensureFresh: lease.ensureFresh,
          close() {
            if (!handedOff) {
              return;
            }
            handedOff = false;
            stream.reset("cancelled", "Interactive stream closed");
            release();
          },
        },
      };
    }
    // Only an admitted stream takes over the lease, until its caller closes it.
    return open().finally(() => {
      if (!handedOff) {
        release();
      }
      signal.throwIfAborted();
    });
  },
);

// DOM events enqueue packets synchronously. The session awaits the write side
// alongside the reader so a failed write also ends an otherwise idle reader.
export function createStreamWriter<Packet>(
  write: (packet: Packet) => Promise<void>,
  signal: AbortSignal,
) {
  let queued: ReadableStreamDefaultController<Packet> | undefined;
  const packets = new ReadableStream<Packet>({
    start(controller) {
      queued = controller;
    },
    cancel() {
      queued = undefined;
    },
  });
  return {
    enqueue(packet: Packet) {
      if (!signal.aborted) {
        queued?.enqueue(packet);
      }
    },
    done: packets.pipeTo(new WritableStream<Packet>({ write }), { signal }),
  };
}
