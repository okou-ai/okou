import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import {
  nodeTunnelContract,
  threadNodeContract,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { MAX_STREAMS } from "@okouai/core/node-tunnel/protocol";
import { TestNode } from "@okouai/core/node-tunnel/__tests__/test-node";
import { literal, number, object, string, tuple, enum as zEnum } from "zod";

import { now } from "../lib/time.ts";
import type { TestContext } from "../signals/__tests__/test-helpers.ts";
import { setPureBrowserIrohDialer$ } from "../signals/node-tunnel-transport.ts";
const endpointId = "a".repeat(64);
const TICKET_TTL_SECONDS = 300;
const HEAD_END = "\r\n\r\n";

const REASON_PHRASES: ReadonlyMap<number, string> = new Map([
  [200, "OK"],
  [401, "Unauthorized"],
  [403, "Forbidden"],
  [404, "Not Found"],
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

interface NodeOptions {
  readonly nodeId: string;
  readonly threadRun?: () => string;
  readonly diagnostics?: LiveRunDiagnostics;
  readonly hasAgent?: (runId: string) => boolean;
  readonly onDiagnosticsOpen?: (
    send: (frame: LiveRunDiagnostics) => void,
    disconnect: () => void,
  ) => void;
  readonly resources?: readonly unknown[];
  readonly direct?: boolean;
  readonly fs: (request: NodeFsRequest) => NodeFsResponse;
  /** Lifetime of the tickets the API issues; five minutes by default. */
  readonly ticketTtlSeconds?: number;
}

interface NodeConnection {
  /** The session's ticket: the hello ticket, then the newest `reauth` one. */
  ticket: string;
}

export function mockTunnelNode(context: TestContext, options: NodeOptions) {
  const tickets = new Map<string, number>();
  const encoder = new TextEncoder();
  const requestBearers: string[] = [];
  const active = new Set<TestNode>();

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

  const agentTarget = options.threadRun ? "svc:agent:context" : "svc:agent";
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
          target: { ...target, runId: threadRun() },
        });
      },
    );
  } else {
    context.mocks.api(
      nodeTunnelContract.connectV3,
      ({ body, query, respond }) => {
        if (body.connectionId !== options.nodeId) {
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

  if (options.diagnostics) {
    context.mocks.api(
      nodeTunnelContract.openAgentContext,
      ({ body, respond }) => {
        if (options.hasAgent && !options.hasAgent(body.runId)) {
          return respond(404, {
            error: { code: "NOT_FOUND", message: "No published service" },
          });
        }
        const ticket = "agent-" + tickets.size;
        const ticketExp = Math.floor(now() / 1000) + 300;
        tickets.set(ticket, ticketExp);
        return respond(200, {
          authorization: {
            ticket,
            ticketExp,
            nodeId: options.nodeId,
          },
          v3: { target },
        });
      },
    );
  }

  function createNode() {
    const connection: NodeConnection = { ticket: "" };
    return new TestNode(
      {
        onClose(closed) {
          active.delete(closed);
        },
        control(message) {
          if (message.type === "hello") {
            const { ticket } = helloSchema.parse(message);
            const ticketExp = tickets.get(ticket);
            if (ticketExp === undefined) {
              throw new Error("hello carried a ticket the API did not issue");
            }
            connection.ticket = ticket;
            return {
              type: "welcome",
              version: 3,
              endpointId,
              transportPath: options.direct ? "direct" : "relay",
              nodeId: options.nodeId,
              kind: options.diagnostics ? "sandbox" : "desktop",
              nodeVersion: "1.8.0",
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
          connection.ticket = ticket;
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
          if (target === agentTarget && options.diagnostics) {
            await stream.accept();
            const send = (frame: LiveRunDiagnostics) => {
              stream.send(encoder.encode(JSON.stringify(frame) + "\n"));
            };
            send(options.diagnostics);
            options.onDiagnosticsOpen?.(send, () => {
              stream.end();
            });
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
          await stream.accept();
          const { readable, writable } = stream.body();
          const request = await new Response(readable).text();
          const response = serve(connection, request);
          await answer(response).pipeTo(writable);
        },
      },
      options.direct,
    );
  }

  /**
   * Runs one request head through `fs`, unless its bearer is not the
   * session's current ticket or that ticket has expired.
   */
  function serve(connection: NodeConnection, head: string): NodeFsResponse {
    const target = /^GET (\S+) HTTP\/1\.1\r\n/u.exec(head)?.[1];
    if (target === undefined) {
      throw new Error(`The fake node only serves GET, got "${head}"`);
    }
    const ticket = head
      .split("\r\n")
      .map((line) => {
        return /^authorization: Bearer (\S+)$/iu.exec(line)?.[1];
      })
      .find((value) => {
        return value !== undefined;
      });
    if (ticket !== undefined) {
      requestBearers.push(ticket);
    }
    if (ticket !== connection.ticket || !unexpired(ticket)) {
      return {
        status: 401,
        body: {
          error: {
            code: "unauthorized",
            message: "Ticket is invalid or expired",
          },
        },
      };
    }
    const url = new URL(target, "http://okou-node");
    return options.fs({ path: url.pathname, query: url.searchParams });
  }

  function answer(response: NodeFsResponse) {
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
    return new Blob([head, body]).stream();
  }

  context.store.set(setPureBrowserIrohDialer$, () => {
    const link = createNode();
    active.add(link);
    return Promise.resolve({ link });
  });
  return {
    activeConnections() {
      return active.size;
    },
    crash() {
      for (const node of active) {
        node.close("Node offline");
      }
    },
    /** Bearer tickets of the `svc:fs` requests the node received, in order. */
    requestBearers(): readonly string[] {
      return [...requestBearers];
    },
  };
}
