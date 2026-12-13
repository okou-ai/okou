import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { PROTOCOL_VERSION } from "@okouai/core/node-tunnel/frames";
import { MAX_STREAMS } from "@okouai/core/node-tunnel/links";
import { TestNode } from "@okouai/core/node-tunnel/__tests__/test-node";
import { literal, number, object, string, tuple, enum as zEnum } from "zod";

import { now } from "../lib/time.ts";
import type { TestContext } from "../signals/__tests__/test-helpers.ts";
import type { BrowserWebSocketPeer } from "../signals/__tests__/test-mocks.ts";

/** The loopback port a node prefers (docs/node-tunnel-protocol.md, L1). */
const NODE_PORT = 43_127;
const NODE_URL = `ws://127.0.0.1:${NODE_PORT}/v2/tunnel`;
const RELAY_URL = "wss://pipe.okou.test";
const RELAY_PIPE_PREFIX = `${RELAY_URL}/v1/pipes/`;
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
  readonly diagnostics?: LiveRunDiagnostics;
  readonly resources?: readonly unknown[];
  /** Answers one `svc:fs` GET; `null` leaves it unanswered. */
  readonly fs: (request: NodeFsRequest) => NodeFsResponse | null;
  /** The node received a request that `fs` leaves unanswered. */
  readonly onUnansweredRequest?: () => void;
  /** Lifetime of the tickets the API issues; five minutes by default. */
  readonly ticketTtlSeconds?: number;
}

/** How the client reaches the node. */
type NodeLink =
  | { readonly kind: "loopback" }
  | {
      readonly kind: "relay";
      /** Whether the node joins the pipe of wake `n` (from 1). */
      readonly answersWake: (wake: number) => boolean;
      /** The client dialed the pipe of a wake the node did not answer. */
      readonly onMissedWake: () => void;
    };

interface NodeConnection {
  /** The session's ticket: the hello ticket, then the newest `reauth` one. */
  ticket: string;
}

/**
 * A test-owned node on the loopback link. The API issues tickets for it and
 * the Platform tunnel client runs normally against its WebSocket: `hello` and
 * `welcome`, `reauth` and `reauthOk`, then one HTTP/1.1 GET per `svc:fs`
 * stream, answered by `fs` when it carries the session's current, unexpired
 * ticket. Anything else a client sends that this node does not model fails
 * the run.
 */
export function mockLoopbackNode(context: TestContext, options: NodeOptions) {
  return mockNode(context, options, { kind: "loopback" });
}

/**
 * The same node behind the pipe relay, for a computer the browser does not
 * run on. The API grants a pipe for every wake and the relay pairs the
 * client with the node on the pipes of the wakes in `answersWake`; on any
 * other pipe the client waits for a node that never comes, as it does after a
 * wake the node missed, and `onMissedWake` runs.
 */
export function mockRelayNode(
  context: TestContext,
  options: NodeOptions & {
    readonly answersWake?: (wake: number) => boolean;
    readonly onMissedWake?: () => void;
  },
) {
  return mockNode(context, options, {
    kind: "relay",
    answersWake:
      options.answersWake ??
      (() => {
        return true;
      }),
    onMissedWake:
      options.onMissedWake ??
      (() => {
        // Nothing to note.
      }),
  });
}

function mockNode(context: TestContext, options: NodeOptions, link: NodeLink) {
  const tickets = new Map<string, number>();
  const nodes = new Map<number, TestNode>();
  const encoder = new TextEncoder();
  const reauthTickets: string[] = [];
  const requestBearers: string[] = [];
  let wakes = 0;

  function unexpired(ticket: string): boolean {
    const ticketExp = tickets.get(ticket);
    return ticketExp !== undefined && ticketExp * 1000 > now();
  }

  context.mocks.api(nodeTunnelContract.createTicket, ({ body, respond }) => {
    if (body.connectionId !== options.nodeId) {
      return respond(404, {
        error: {
          code: "NOT_FOUND",
          message: "Remote Device connection not found",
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
      nodeId: options.nodeId,
      localPort: link.kind === "loopback" ? NODE_PORT : null,
    });
  });

  if (link.kind === "relay") {
    function grant() {
      wakes += 1;
      return {
        mode: "tunnel" as const,
        pipeId: pipeIdOf(wakes),
        sub: "org_test:user_test",
        port: 1,
        exp: Math.floor(now() / 1000) + TICKET_TTL_SECONDS,
        clientSig: "C".repeat(43),
        relayUrl: RELAY_URL,
      };
    }
    context.mocks.api(nodeTunnelContract.createPipe, ({ respond }) => {
      return respond(200, grant());
    });
    if (options.diagnostics) {
      context.mocks.api(nodeTunnelContract.openAgentContext, ({ respond }) => {
        const pipe = grant();
        const ticket = "agent-" + pipe.pipeId;
        tickets.set(ticket, pipe.exp);
        return respond(200, {
          authorization: {
            ticket,
            ticketExp: pipe.exp,
            nodeId: options.nodeId,
            localPort: null,
          },
          grant: pipe,
        });
      });
    }
  }

  function createNode(peer: BrowserWebSocketPeer) {
    const connection: NodeConnection = { ticket: "" };
    return new TestNode(
      (bytes) => {
        peer.receiveBinary(bytes);
      },
      {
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
              version: PROTOCOL_VERSION,
              nodeId: options.nodeId,
              kind: options.diagnostics ? "sandbox" : "desktop",
              nodeVersion: "1.8.0",
              services: options.diagnostics
                ? ["svc:agent"]
                : options.resources
                  ? ["svc:resources"]
                  : ["svc:meta", "svc:fs"],
              limits: { maxStreams: MAX_STREAMS },
              sessionId: `session-${peer.id}`,
              ticketExp,
            };
          }
          const { ticket } = reauthSchema.parse(message);
          reauthTickets.push(ticket);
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
          const { target } = openSchema.parse(header);
          if (target === "svc:agent" && options.diagnostics) {
            await stream.accept();
            stream.send(
              encoder.encode(JSON.stringify(options.diagnostics) + "\n"),
            );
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
          if (response === null) {
            options.onUnansweredRequest?.();
            return;
          }
          await answer(response).pipeTo(writable);
        },
      },
    );
  }

  /**
   * Runs one request head through `fs`, unless its bearer is not the
   * session's current ticket or that ticket has expired.
   */
  function serve(
    connection: NodeConnection,
    head: string,
  ): NodeFsResponse | null {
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

  const sockets = context.mocks.browser.webSocket(
    () => {
      // A node ignores text messages.
      return null;
    },
    {
      onConnecting: (url, socket) => {
        if (link.kind !== "relay" || !url.startsWith(RELAY_PIPE_PREFIX)) {
          return;
        }
        const wake = wakeOfPipeUrl(url);
        if (!link.answersWake(wake)) {
          link.onMissedWake();
          return;
        }
        queueMicrotask(() => {
          socket.open();
          socket.receive(JSON.stringify({ type: "paired" }));
        });
      },
      onBinary: (bytes, url, peer) => {
        // A real socket never answers inside the caller's own send.
        queueMicrotask(() => {
          const expected =
            link.kind === "loopback"
              ? url === NODE_URL
              : url.startsWith(RELAY_PIPE_PREFIX);
          if (!expected) {
            throw new Error(`Unexpected node tunnel endpoint ${url}`);
          }
          const node = nodes.get(peer.id) ?? createNode(peer);
          nodes.set(peer.id, node);
          node.onData(bytes);
        });
      },
    },
  );

  return {
    /** Closes every open session without a close handshake, as a crashed node does. */
    crash(): void {
      sockets.disconnect(NODE_URL, { code: 1006, wasClean: false });
    },
    /** Tickets the client re-authenticated its sessions with, in order. */
    reauthTickets(): readonly string[] {
      return [...reauthTickets];
    },
    /** Bearer tickets of the `svc:fs` requests the node received, in order. */
    requestBearers(): readonly string[] {
      return [...requestBearers];
    },
  };
}

/** The 43-character pipe ID the API grants for wake `wake`. */
function pipeIdOf(wake: number): string {
  return `pipe-${String(wake).padStart(38, "0")}`;
}

function wakeOfPipeUrl(url: string): number {
  const pipeId = new URL(url).pathname.replace("/v1/pipes/", "");
  return Number(pipeId.replace("pipe-", ""));
}
