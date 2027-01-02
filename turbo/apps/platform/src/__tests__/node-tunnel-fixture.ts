import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import {
  nodeTunnelContract,
  threadNodeContract,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { MAX_STREAMS } from "@okouai/core/node-tunnel/protocol";
import {
  TestNode,
  type TestStream,
} from "@okouai/core/node-tunnel/__tests__/test-node";
import { createIrohWasmDialer } from "@okouai/tunnel-wasm";
import { literal, number, object, string, tuple, enum as zEnum } from "zod";

import { now } from "../lib/time.ts";
import type { TestContext } from "../signals/__tests__/test-helpers.ts";
import { setPureBrowserIrohDialer$ } from "../signals/node-tunnel-transport.ts";
import { createDeferredPromise } from "../signals/utils.ts";
const endpointId = "a".repeat(64);
const TICKET_TTL_SECONDS = 300;
const HEAD_END = "\r\n\r\n";

const REASON_PHRASES: ReadonlyMap<number, string> = new Map([
  [200, "OK"],
  [400, "Bad Request"],
  [401, "Unauthorized"],
  [403, "Forbidden"],
  [404, "Not Found"],
  [409, "Conflict"],
]);

const helloSchema = object({
  type: literal("hello"),
  versions: tuple([number(), number()]),
  ticket: string(),
  client: object({ kind: zEnum(["web", "cli"]), version: string() }),
});
const reauthSchema = object({ type: literal("reauth"), ticket: string() });
const openSchema = object({ target: string() });

interface NodeFsRequest {
  /** Request path without its query, such as `/v1/fs/list`. */
  readonly path: string;
  readonly query: URLSearchParams;
}

interface NodeFsResponse {
  readonly status: number;
  readonly body: unknown;
}

export type PublicationRejection =
  | "publication_stale"
  | "publication_unavailable"
  | "publication_withdrawn"
  | "shutdown";

interface NodeOptions {
  readonly nodeId: string;
  readonly threadRun?: () => string;
  readonly relayWakeRequested?: boolean;
  readonly controlAvailable?: () => boolean;
  readonly publication?: {
    discover: () => string;
    hello: () => PublicationRejection | undefined;
  };
  readonly diagnostics?: LiveRunDiagnostics;
  readonly onDiagnosticsOpen?: (
    send: (frame: LiveRunDiagnostics) => void,
    disconnect: () => void,
  ) => void;
  readonly resources?: readonly unknown[];
  readonly endResources?: () => boolean;
  readonly chromeProfiles?: () => readonly {
    profileId: string;
    name: string;
  }[];
  readonly direct?: boolean;
  readonly fs: (
    request: NodeFsRequest,
  ) => NodeFsResponse | Promise<NodeFsResponse>;
  /** Lifetime of the tickets the API issues; five minutes by default. */
  readonly ticketTtlSeconds?: number;
}

export function mockTunnelNode(context: TestContext, options: NodeOptions) {
  const tickets = new Map<string, number>();
  const encoder = new TextEncoder();
  const fsSessionTickets: string[] = [];
  const active = new Set<TestNode>();
  let withholdWelcome: (() => void) | undefined;
  let pendingDiagnosticsOpen: Promise<void> | undefined;
  let pauseProfiles: (() => void) | undefined;
  let resetSubscription:
    ((onClose: () => void, error?: Error) => void) | undefined;

  const target = {
    nodeId: options.nodeId,
    endpointId,
    relayUrls: ["https://wnam.relay.okou.site"],
    directAddrs: [],
  };

  function unexpired(ticket: string): boolean {
    const ticketExp = tickets.get(ticket);
    return ticketExp !== undefined && ticketExp * 1000 > now();
  }

  const agentTarget = "svc:agent:context";
  if (options.threadRun) {
    const threadRun = options.threadRun;
    context.mocks.api(
      threadNodeContract.connectV3,
      ({ body, query, respond }) => {
        if (
          body.threadId !== options.nodeId ||
          body.target !== agentTarget ||
          query.service !== "sandbox"
        ) {
          throw new Error("Unexpected Thread target");
        }
        const ticket = "thread-" + tickets.size;
        const ticketExp = Math.floor(now() / 1000) + 60;
        tickets.set(ticket, ticketExp);
        return respond(200, {
          ticket,
          ticketExp,
          target: {
            ...target,
            runId: threadRun(),
            relayWakeRequested: options.relayWakeRequested,
            publicationEpoch: options.publication?.discover() ?? "a".repeat(32),
          },
        });
      },
    );
  } else {
    context.mocks.api(
      nodeTunnelContract.connectV3,
      ({ body, query, respond }) => {
        if (body.deviceId !== options.nodeId) {
          return respond(404, {
            error: {
              code: "NOT_FOUND",
              message: "Remote Device connection not found",
            },
          });
        }
        if (query.service !== "control") {
          throw new Error("Expected a Control ticket");
        }
        if (options.controlAvailable?.() === false) {
          return respond(500, {
            error: {
              code: "INTERNAL_SERVER_ERROR",
              message: "Unable to connect",
            },
          });
        }
        const ticket = `node-ticket-${tickets.size + 1}`;
        const ticketExp =
          Math.floor(now() / 1000) +
          (options.ticketTtlSeconds ?? TICKET_TTL_SECONDS);
        tickets.set(ticket, ticketExp);
        return respond(200, {
          ticket,
          ticketExp,
          service: query.service,
          target,
        });
      },
    );
  }

  function createNode() {
    let sessionTicket: string | undefined;
    let onSessionClose: (() => void) | undefined;
    const node = new TestNode(
      {
        onClose(closed) {
          active.delete(closed);
          onSessionClose?.();
        },
        control(message) {
          if (message.type === "hello") {
            const { ticket } = helloSchema.parse(message);
            const ticketExp = tickets.get(ticket);
            if (ticketExp === undefined) {
              throw new Error("hello carried a ticket the API did not issue");
            }
            const rejection = options.publication?.hello();
            if (rejection === "shutdown") {
              node.close("iroh-wasm connection closed: node_shutdown");
              return;
            }
            if (rejection === "publication_withdrawn") {
              node.close("iroh-wasm connection closed: publication_withdrawn");
              return;
            }
            if (rejection) {
              return {
                type: "error",
                code: rejection,
                message: "No matching publication",
              };
            }
            sessionTicket = ticket;
            if (withholdWelcome) {
              withholdWelcome();
              withholdWelcome = undefined;
              return;
            }
            return {
              type: "welcome",
              version: 3,
              endpointId,
              transportPath: options.direct ? "direct" : "relay",
              nodeId: options.nodeId,
              kind: options.diagnostics ? "sandbox" : "desktop",
              nodeVersion: "1.8.0",
              sessionHttp: true,
              services: options.diagnostics ? [agentTarget] : ["svc:control"],
              limits: { maxStreams: MAX_STREAMS },
              sessionId: crypto.randomUUID(),
              ticketExp,
            };
          }
          const { ticket } = reauthSchema.parse(message);
          if (!unexpired(ticket)) {
            return {
              type: "error",
              code: "ticket_invalid",
              message: "Ticket is invalid or expired",
            };
          }
          sessionTicket = ticket;
          return { type: "reauthOk", ticketExp: tickets.get(ticket) };
        },
        async open(stream, header) {
          const { target } = !options.diagnostics
            ? {
                target:
                  "svc:" +
                  object({
                    target: literal("svc:control"),
                    operation: string(),
                  }).parse(header).operation,
              }
            : openSchema.parse(header);
          if (target === agentTarget || target === "svc:resources") {
            resetSubscription = (onClose, error) => {
              onSessionClose = onClose;
              if (error) {
                stream.abort(error);
              } else {
                stream.reset();
              }
            };
          }
          if (target === agentTarget && options.diagnostics) {
            if (pendingDiagnosticsOpen) {
              const opening = pendingDiagnosticsOpen;
              pendingDiagnosticsOpen = undefined;
              await opening;
            }
            await stream.accept();
            const reader = stream.body().readable.getReader();
            const { value } = await reader.read();
            reader.releaseLock();
            const selector = new TextDecoder().decode(value);
            const send = (frame: LiveRunDiagnostics) => {
              const snapshot = {
                ...frame,
                harness:
                  selector === "V" || selector === "TV"
                    ? frame.harness
                    : undefined,
              };
              stream.send(encoder.encode(JSON.stringify(snapshot) + "\n"));
            };
            send(options.diagnostics);
            options.onDiagnosticsOpen?.(send, () => {
              stream.end();
            });
            return;
          }
          if (target === "svc:chrome-profiles" && options.chromeProfiles) {
            await stream.accept();
            const profiles = options.chromeProfiles();
            const data = encoder.encode(
              JSON.stringify(
                profiles.map((p) => {
                  return {
                    ...p,
                    version: "0.1.0",
                    compatible: true,
                    active: 0,
                  };
                }),
              ),
            );
            const frame = new Uint8Array(data.length + 4);
            new DataView(frame.buffer).setUint32(0, data.length);
            frame.set(data, 4);
            if (pauseProfiles) {
              const partial = pauseProfiles;
              pauseProfiles = undefined;
              const writer = stream.body().writable.getWriter();
              await writer.write(frame.subarray(0, 2));
              writer.releaseLock();
              partial();
              return;
            }
            stream.send(frame.subarray(0, 2));
            stream.send(frame.subarray(2));
            stream.end();
            return;
          }
          if (target === "svc:resources" && options.resources) {
            await stream.accept();
            const request = await new Response(stream.body().readable).text();
            if (
              !request.startsWith("GET /v1/resources ") ||
              !request.includes("text/event-stream")
            ) {
              throw new Error("Expected a node resource subscription");
            }
            if (options.endResources?.()) {
              stream.send(
                encoder.encode(
                  "HTTP/1.1 200 OK\r\nContent-Length: 0" + HEAD_END,
                ),
              );
              stream.end();
              return;
            }
            stream.send(
              encoder.encode(
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream" +
                  HEAD_END +
                  "data: ",
              ),
            );
            stream.send(
              encoder.encode(
                options.resources
                  .map((value) => {
                    return JSON.stringify(value);
                  })
                  .join("\n\ndata: ") + "\n\n",
              ),
            );
            return;
          }
          if (target !== "svc:fs") {
            await stream.sendHeader({
              type: "error",
              code: "refused",
              message: "Unknown target",
            });
            return;
          }
          // The node authorizes the stream at open using Hello or the latest Reauth.
          if (sessionTicket === undefined || !unexpired(sessionTicket)) {
            await stream.sendHeader({
              type: "error",
              code: "unauthorized",
              message: "Ticket is invalid or expired",
            });
            return;
          }
          fsSessionTickets.push(sessionTicket);
          await serveNodeFs(stream, options.fs);
        },
      },
      options.direct,
    );
    return node;
  }

  let pendingDial: ReturnType<typeof createIrohWasmDialer> | undefined;
  context.store.set(setPureBrowserIrohDialer$, (params) => {
    if (pendingDial) {
      const dial = pendingDial;
      pendingDial = undefined;
      return dial(params);
    }
    const link = createNode();
    active.add(link);
    return Promise.resolve({ link });
  });
  return {
    stallNextDial() {
      const started = context.mocks.deferred<void>();
      const dial = createDeferredPromise<never>(
        { rejection: "owner" },
        context.signal,
      );
      pendingDial = createIrohWasmDialer({
        loadWasm: () => {
          return Promise.resolve();
        },
        connectFn() {
          started.resolve();
          return dial.promise;
        },
      });
      return {
        started: started.promise,
        reject: dial.reject,
      };
    },
    activeConnections() {
      return active.size;
    },
    stallNextDiagnosticsOpen() {
      const opening = createDeferredPromise<void>(
        { rejection: "owner" },
        context.signal,
      );
      pendingDiagnosticsOpen = opening.promise;
      return opening;
    },
    // Reset just the stream. The client closes the session during cleanup.
    resetSubscription(onClose: () => void, error?: Error) {
      if (!resetSubscription) {
        throw new Error("No subscription to reset");
      }
      resetSubscription(onClose, error);
    },
    withholdNextWelcome() {
      const hello = context.mocks.deferred<void>();
      withholdWelcome = hello.resolve;
      return hello.promise;
    },
    withholdNextProfileList() {
      const partial = context.mocks.deferred<void>();
      pauseProfiles = partial.resolve;
      return partial.promise;
    },
    crash() {
      for (const node of active) {
        node.close("Node offline");
      }
    },
    closeTransport(cause: "publication_withdrawn" | "timeout") {
      for (const node of active) {
        node.close(
          `iroh-wasm connection closed: ${cause}`,
          `iroh-wasm stream read error: ${cause}`,
        );
      }
    },
    /** Session tickets that authorized the file streams, in order. */
    fsSessionTickets(): readonly string[] {
      return [...fsSessionTickets];
    },
  };
}

export async function serveNodeFs(stream: TestStream, fs: NodeOptions["fs"]) {
  await stream.accept();
  const { readable, writable } = stream.body();
  const request = await new Response(readable).text();
  const target = /^GET (\S+) HTTP\/1\.1\r\n/u.exec(request)?.[1];
  if (target === undefined) {
    throw new Error(`The fake node only serves GET, got "${request}"`);
  }
  const url = new URL(target, "http://okou-node");
  const response = await fs({ path: url.pathname, query: url.searchParams });
  const encoder = new TextEncoder();
  const body = encoder.encode(JSON.stringify(response.body));
  const head = encoder.encode(
    [
      `HTTP/1.1 ${response.status} ${REASON_PHRASES.get(response.status) ?? "Internal Server Error"}`,
      "Content-Type: application/json; charset=utf-8",
      `Content-Length: ${body.byteLength}`,
      "Cache-Control: no-store",
      "Connection: close",
    ].join("\r\n") + HEAD_END,
  );
  await new Blob([head, body]).stream().pipeTo(writable);
}
