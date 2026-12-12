import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  CONNECTION_WINDOW_BYTES,
  FRAME,
  MAX_FRAME_PAYLOAD_BYTES,
  MAX_STREAMS,
  PROTOCOL_VERSION,
  STREAM_WINDOW_BYTES,
  decodeFrame,
  decodeJson,
  decodeUint32,
  encodeFrame,
  encodeJson,
  encodeUint32,
  type TunnelFrame,
} from "@okouai/core/node-tunnel/frames";
import { literal, number, object, string, tuple, enum as zEnum } from "zod";

import { now } from "../lib/time.ts";
import type { TestContext } from "../signals/__tests__/test-helpers.ts";
import type { BrowserWebSocketPeer } from "../signals/__tests__/test-mocks.ts";

/** The loopback port a node prefers (docs/node-tunnel-protocol.md, L1). */
const NODE_PORT = 43_127;
const NODE_URL = `ws://127.0.0.1:${NODE_PORT}/v1/tunnel`;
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
const controlSchema = object({ type: string() });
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
  /** Connection send credit left; WINDOW frames on stream 0 return it. */
  credit: number;
  /** Request text received so far on each open `svc:fs` stream. */
  readonly requests: Map<number, string>;
}

/**
 * A test-owned node on the loopback link. The API issues tickets for it and
 * the Platform tunnel client runs normally against its WebSocket: `hello` and
 * `welcome`, `reauth` and `reauthOk`, then one HTTP/1.1 GET per `svc:fs`
 * stream, answered by `fs` when it carries the session's current, unexpired
 * ticket. Anything else a client sends that this node does not model fails
 * the run.
 *
 * It serves small exchanges only. Responses must fit the send credit it holds,
 * and it never returns receive credit: a GET head is a few hundred bytes
 * against a 4 MiB window.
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
  const connections = new Map<number, NodeConnection>();
  /** Next sequence number of each relay socket's node frames. */
  const relaySeq = new Map<number, number>();
  const encoder = new TextEncoder();
  const decoder = new TextDecoder();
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
    context.mocks.api(nodeTunnelContract.createPipe, ({ respond }) => {
      wakes += 1;
      return respond(200, {
        mode: "tunnel",
        pipeId: pipeIdOf(wakes),
        sub: "org_test:user_test",
        port: 1,
        exp: Math.floor(now() / 1000) + TICKET_TTL_SECONDS,
        clientSig: "C".repeat(43),
        relayUrl: RELAY_URL,
      });
    });
  }

  function send(
    peer: BrowserWebSocketPeer,
    type: number,
    streamId: number,
    payload?: Uint8Array,
  ): void {
    // Over the relay, node frames carry their sequence number (L2).
    const seq = relaySeq.get(peer.id);
    if (seq !== undefined) {
      relaySeq.set(peer.id, seq + 1);
    }
    peer.receiveBinary(encodeFrame(type, streamId, payload, seq));
  }

  function welcome(peer: BrowserWebSocketPeer, payload: Uint8Array): void {
    const hello = helloSchema.parse(decodeJson(payload));
    const ticketExp = tickets.get(hello.ticket);
    if (ticketExp === undefined) {
      throw new Error("hello carried a ticket the API did not issue");
    }
    connections.set(peer.id, {
      ticket: hello.ticket,
      credit: CONNECTION_WINDOW_BYTES,
      requests: new Map(),
    });
    send(
      peer,
      FRAME.CONTROL,
      0,
      encodeJson({
        type: "welcome",
        version: PROTOCOL_VERSION,
        nodeId: options.nodeId,
        kind: "desktop",
        nodeVersion: "1.8.0",
        services: ["svc:meta", "svc:fs"],
        limits: {
          maxStreams: MAX_STREAMS,
          maxFramePayload: MAX_FRAME_PAYLOAD_BYTES,
          streamWindow: STREAM_WINDOW_BYTES,
          connectionWindow: CONNECTION_WINDOW_BYTES,
        },
        sessionId: `session-${peer.id}`,
        ticketExp,
      }),
    );
  }

  /** Moves the session to a new ticket, as the node does for `reauth`. */
  function reauth(
    peer: BrowserWebSocketPeer,
    connection: NodeConnection,
    payload: Uint8Array,
  ): void {
    const { ticket } = reauthSchema.parse(decodeJson(payload));
    reauthTickets.push(ticket);
    if (!unexpired(ticket)) {
      send(
        peer,
        FRAME.CONTROL,
        0,
        encodeJson({
          type: "error",
          code: "ticket_invalid",
          message: "Ticket is invalid or expired",
        }),
      );
      return;
    }
    connection.ticket = ticket;
    send(
      peer,
      FRAME.CONTROL,
      0,
      encodeJson({ type: "reauthOk", ticketExp: tickets.get(ticket) }),
    );
  }

  function open(
    peer: BrowserWebSocketPeer,
    connection: NodeConnection,
    frame: TunnelFrame,
  ): void {
    const { target } = openSchema.parse(decodeJson(frame.payload));
    if (target !== "svc:fs") {
      send(
        peer,
        FRAME.RST,
        frame.streamId,
        encodeJson({ code: "refused", message: "Unknown target" }),
      );
      return;
    }
    connection.requests.set(frame.streamId, "");
    send(peer, FRAME.OPEN_OK, frame.streamId);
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

  /** Writes the response the way the node does, then half-closes the stream. */
  function answer(
    peer: BrowserWebSocketPeer,
    connection: NodeConnection,
    streamId: number,
    response: NodeFsResponse,
  ): void {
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
    const bytes = new Uint8Array(head.byteLength + body.byteLength);
    bytes.set(head, 0);
    bytes.set(body, head.byteLength);
    // This node never waits for WINDOW, so a response must fit its credit.
    if (bytes.byteLength > Math.min(STREAM_WINDOW_BYTES, connection.credit)) {
      throw new Error("The response exceeds the fake node's send window");
    }
    connection.credit -= bytes.byteLength;
    for (
      let offset = 0;
      offset < bytes.byteLength;
      offset += MAX_FRAME_PAYLOAD_BYTES
    ) {
      send(
        peer,
        FRAME.DATA,
        streamId,
        bytes.slice(offset, offset + MAX_FRAME_PAYLOAD_BYTES),
      );
    }
    send(peer, FRAME.END, streamId);
  }

  function data(
    peer: BrowserWebSocketPeer,
    connection: NodeConnection,
    frame: TunnelFrame,
  ): void {
    const received = connection.requests.get(frame.streamId);
    if (received === undefined) {
      // The request on this stream was already answered or reset.
      return;
    }
    const text = received + decoder.decode(frame.payload);
    const headEnd = text.indexOf(HEAD_END);
    if (headEnd === -1) {
      connection.requests.set(frame.streamId, text);
      return;
    }
    connection.requests.delete(frame.streamId);
    const response = serve(
      connection,
      text.slice(0, headEnd + HEAD_END.length),
    );
    if (response === null) {
      options.onUnansweredRequest?.();
      return;
    }
    answer(peer, connection, frame.streamId, response);
  }

  function receive(peer: BrowserWebSocketPeer, bytes: Uint8Array): void {
    const frame = decodeFrame(bytes);
    if (!frame) {
      throw new Error("The tunnel client sent an invalid frame");
    }
    if (frame.type === FRAME.ACK || frame.type === FRAME.RESUME) {
      // Relay link bookkeeping; this node never needs a replay.
      return;
    }
    const connection = connections.get(peer.id);
    if (frame.type === FRAME.CONTROL) {
      const { type } = controlSchema.parse(decodeJson(frame.payload));
      if (type === "hello") {
        welcome(peer, frame.payload);
      } else if (type === "reauth" && connection) {
        reauth(peer, connection, frame.payload);
      } else {
        throw new Error(`Unexpected control message ${type} from a client`);
      }
      return;
    }
    if (!connection) {
      throw new Error("The tunnel client sent a frame before hello");
    }
    switch (frame.type) {
      case FRAME.OPEN: {
        open(peer, connection, frame);
        return;
      }
      case FRAME.DATA: {
        data(peer, connection, frame);
        return;
      }
      case FRAME.WINDOW: {
        if (frame.streamId === 0) {
          connection.credit += decodeUint32(frame.payload) ?? 0;
        }
        return;
      }
      case FRAME.RST: {
        connection.requests.delete(frame.streamId);
        return;
      }
      case FRAME.END: {
        // A GET is answered from its head, before the client half-closes.
        if (connection.requests.has(frame.streamId)) {
          throw new Error("The tunnel client ended a request without a head");
        }
        return;
      }
      default: {
        throw new Error(`Unexpected frame type ${frame.type} from a client`);
      }
    }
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
          // The relay pairs the client with the node, which resumes first.
          socket.open();
          relaySeq.set(socket.id, 0);
          socket.receive(JSON.stringify({ type: "paired" }));
          socket.receiveBinary(encodeFrame(FRAME.RESUME, 0, encodeUint32(0)));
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
          receive(peer, bytes);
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
