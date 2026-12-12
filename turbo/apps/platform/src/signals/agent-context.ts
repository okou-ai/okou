import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type {
  NodeTunnelPipeGrant,
  NodeTunnelTicket,
} from "@okouai/api-contracts/contracts/node-tunnel";
import {
  contextSnapshotSchema,
  type ContextSnapshot,
} from "@okouai/core/node-tunnel/agent-context";
import { openRelayTunnel } from "@okouai/core/node-tunnel/index";
import { command, state } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { onRef, waitLoopUntil } from "./utils.ts";

async function readContext(
  issued: { authorization: NodeTunnelTicket; grant: NodeTunnelPipeGrant },
  signal: AbortSignal,
  update: (snapshot: ContextSnapshot) => void,
) {
  const session = await openRelayTunnel({
    grant: issued.grant,
    ticket: issued.authorization.ticket,
    expectedNodeId: issued.authorization.nodeId,
    client: { kind: "web", version: __OKOU_APP_VERSION__ },
    signal,
  });
  const close = () => {
    return session.close("Context panel closed");
  };
  signal.addEventListener("abort", close, { once: true });
  const consume = async () => {
    const stream = await session.openStream("svc:agent", { signal });
    const reader = stream.readable.getReader();
    const decoder = new TextDecoder();
    let pending = "";
    while (!signal.aborted) {
      const { done, value } = await reader.read();
      signal.throwIfAborted();
      if (done) {
        return;
      }
      const lines = (pending + decoder.decode(value, { stream: true })).split(
        "\n",
      );
      pending = lines.pop() ?? "";
      if (pending.length > 2048) {
        throw new Error("Invalid context frame");
      }
      for (const line of lines) {
        update(contextSnapshotSchema.parse(JSON.parse(line)));
      }
    }
  };
  await consume().finally(() => {
    signal.removeEventListener("abort", close);
    close();
  });
}

export function createAgentContext(runId: string) {
  const snapshot$ = state<ContextSnapshot | null>(null);
  const phase$ = state<"connecting" | "unavailable" | "live">("connecting");
  const attempt$ = state(0);
  const mount$ = onRef(
    command(
      async ({ get, set }, _element: HTMLDivElement, signal: AbortSignal) => {
        set(phase$, "connecting");
        let misses = 0;
        // Renew a closed or expired stream with a fresh single-use offer.
        await waitLoopUntil(
          async () => {
            const connect = async () => {
              const response = await accept(
                get(apiClient$)(nodeTunnelContract).openAgentContext({
                  body: { runId },
                  fetchOptions: { signal },
                }),
                [200, 400, 403, 404, 409],
                signal,
                { showErrorToast: false },
              );
              signal.throwIfAborted();
              if (response.status !== 200) {
                return response.status;
              }
              await readContext(response.body, signal, (value) => {
                misses = 0;
                set(snapshot$, value);
                set(phase$, "live");
              });
              return 200;
            };
            const [result] = await Promise.allSettled([connect()]);
            signal.throwIfAborted();
            if (
              ++misses >= 4 ||
              (result.status === "fulfilled" && result.value === 403)
            ) {
              set(phase$, "unavailable");
              return true;
            }
            set(phase$, "connecting");
            return false;
          },
          1500,
          signal,
        );
      },
    ),
  );
  return {
    runId,
    snapshot$,
    phase$,
    mount$,
    attempt$,
    retry$: command(({ set }) => {
      set(attempt$, (n) => {
        return n + 1;
      });
    }),
  };
}
