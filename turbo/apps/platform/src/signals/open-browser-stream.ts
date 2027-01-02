import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { LocalBridgeResponseError } from "@okouai/core/node-tunnel/v3/loopback";
import { command } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { tryAcquireControl$, ControlRefused } from "./node-tunnel-transport.ts";

export const openBrowserStream$ = command(
  async (
    { get, set },
    deviceId: string,
    purpose: "terminal" | "desktop" | "agent" | "agentList",
    signal: AbortSignal,
  ) => {
    const operation = purpose === "agentList" ? "agent" : purpose;
    const control = await set(tryAcquireControl$, deviceId, signal);
    signal.throwIfAborted();
    if (control.kind === "error") {
      if (control.error instanceof ControlRefused) {
        return control.error.response;
      }
      if (
        purpose === "agentList" &&
        control.error instanceof LocalBridgeResponseError &&
        control.error.code === "dial_timeout"
      ) {
        return { status: "disconnected" as const, body: control };
      }
      throw control.error;
    }
    const { lease } = control;
    const { session, release } = lease;
    let handedOff = false;
    async function open() {
      const api = get(apiClient$)(nodeTunnelContract);
      const body = {
        deviceId,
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
  strategy?: QueuingStrategy<Packet>,
) {
  let queued: ReadableStreamDefaultController<Packet> | undefined;
  const packets = new ReadableStream<Packet>(
    {
      start(controller) {
        queued = controller;
      },
      cancel() {
        queued = undefined;
      },
    },
    strategy,
  );
  return {
    enqueue(packet: Packet) {
      if (signal.aborted || !queued || queued.desiredSize === null) {
        return;
      }
      if (strategy?.size && strategy.size(packet) > queued.desiredSize) {
        queued.error(new Error("Interactive stream write queue full"));
        return;
      }
      queued.enqueue(packet);
    },
    done: packets.pipeTo(
      new WritableStream<Packet>({
        write(packet) {
          signal.throwIfAborted();
          return write(packet);
        },
      }),
      { signal },
    ),
  };
}
