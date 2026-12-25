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

interface LocalAgentMock {
  readonly rejectSession?: () => "reset" | "refused";
  readonly summary?: (
    send: (snapshot: unknown) => void,
    close: () => void,
  ) => void;
  readonly sessions?: (
    path: string,
    send: (snapshot: unknown) => void,
    close: () => void,
  ) => void;
  readonly approve?: (
    approvalId: string,
    body: unknown,
  ) => NodeFsResponse | Promise<NodeFsResponse>;
}

interface NodeOptions {
  readonly nodeId: string;
  readonly threadRun?: () => string;
  readonly diagnostics?: LiveRunDiagnostics;
  readonly onDiagnosticsOpen?: (
    send: (frame: LiveRunDiagnostics) => void,
    disconnect: () => void,
  ) => void;
  readonly resources?: readonly unknown[];
  readonly endResources?: () => boolean;
  readonly localAgent?: LocalAgentMock;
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

  async function serveLocalAgentStream(
    stream: Parameters<
      NonNullable<ConstructorParameters<typeof TestNode>[0]["open"]>
    >[0],
    localAgent: LocalAgentMock,
  ) {
    const requestText = await new Response(stream.body().readable).text();
    const [headPart = "", bodyPart = ""] = requestText.split(HEAD_END);
    const firstLine = headPart.split("\r\n")[0] ?? "";
    const match = /^(GET|POST) (\S+) HTTP\/1\.1$/u.exec(firstLine);
    if (!match) {
      throw new Error(`Invalid svc:local-agent request "${firstLine}"`);
    }
    const method = match[1];
    const url = new URL(match[2] ?? "/", "http://okou-node");
    // The HTTP request is pipelined, so a node can refuse the sessions
    // stream without interrupting the sidebar summary on the same tunnel.
    if (
      url.pathname === "/v1/local-agent/sessions" &&
      localAgent.rejectSession
    ) {
      if (localAgent.rejectSession() === "reset") {
        stream.reset();
      } else {
        await stream.sendHeader({
          type: "error",
          code: "refused",
          message: "Unknown service",
        });
      }
      return;
    }
    await stream.accept();
    if (
      method === "GET" &&
      (url.pathname === "/v1/local-agent/summary" ||
        url.pathname === "/v1/local-agent/sessions")
    ) {
      stream.send(
        encoder.encode(
          "HTTP/1.0 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store" +
            HEAD_END,
        ),
      );
      const send = (snapshot: unknown) => {
        stream.send(encoder.encode(`data: ${JSON.stringify(snapshot)}\n\n`));
      };
      const close = () => {
        stream.end();
      };
      if (url.pathname === "/v1/local-agent/summary") {
        localAgent.summary?.(send, close);
      } else {
        localAgent.sessions?.(url.searchParams.get("path") ?? "", send, close);
      }
      return;
    }
    if (
      method === "POST" &&
      url.pathname.startsWith("/v1/local-agent/approvals/")
    ) {
      const id = decodeURIComponent(
        url.pathname.slice("/v1/local-agent/approvals/".length),
      );
      const parsed = bodyPart ? (JSON.parse(bodyPart) as unknown) : {};
      const response = localAgent.approve
        ? await localAgent.approve(id, parsed)
        : { status: 404, body: { error: { code: "not_found" } } };
      await answer(response).pipeTo(stream.body().writable);
      return;
    }
    await answer({
      status: 404,
      body: { error: { code: "not_found" } },
    }).pipeTo(stream.body().writable);
  }

  function createNode() {
    let sessionTicket: string | undefined;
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
            sessionTicket = ticket;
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
          if (target === agentTarget && options.diagnostics) {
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
          if (target === "svc:local-agent" && options.localAgent) {
            await serveLocalAgentStream(stream, options.localAgent);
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
          await stream.accept();
          const { readable, writable } = stream.body();
          const request = await new Response(readable).text();
          const response = await serve(request);
          await answer(response).pipeTo(writable);
        },
      },
      options.direct,
    );
  }

  function serve(head: string) {
    const target = /^GET (\S+) HTTP\/1\.1\r\n/u.exec(head)?.[1];
    if (target === undefined) {
      throw new Error(`The fake node only serves GET, got "${head}"`);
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
    /** Session tickets that authorized the file streams, in order. */
    fsSessionTickets(): readonly string[] {
      return [...fsSessionTickets];
    },
  };
}
