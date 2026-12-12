import { randomUUID } from "node:crypto";
import { EventEmitter, once } from "node:events";
import { createServer } from "node:net";
import {
  decodeFrame,
  decodeJson,
  encodeFrame,
  encodeJson,
  FRAME,
  PROTOCOL_VERSION,
  MAX_STREAMS,
  MAX_FRAME_PAYLOAD_BYTES,
  STREAM_WINDOW_BYTES,
  CONNECTION_WINDOW_BYTES,
} from "@okouai/core/node-tunnel/frames";
import { http, HttpResponse, ws } from "msw";
import { describe, it, expect, onTestFinished } from "vitest";
import { testContext } from "../../test/cli-context";
import {
  desktop,
  exchange,
  forward,
  listen,
  pipe,
  tickets,
} from "./forwarding";

const cli = testContext();

function echoNode() {
  const link = ws.link("ws://127.0.0.1:43127/v1/tunnel");
  const nodeId = randomUUID();
  const threadId = randomUUID();
  const ticketExp = Math.floor(Date.now() / 1000) + 300;
  const events = new EventEmitter();
  const issued: unknown[] = [];
  const streams: unknown[] = [];
  const close = () => {
    for (const peer of link.clients) peer.close(1000, "Studio offline");
  };
  onTestFinished(close);
  cli.use(
    http.post(tickets, async ({ request }) => {
      issued.push(await request.json());
      return HttpResponse.json({
        nodeId,
        ticket: "studio-ticket",
        ticketExp,
        threadId,
        threadTitle: "Preview",
        localPort: 43127,
      });
    }),
    link.addEventListener("connection", ({ client }) => {
      client.addEventListener("close", () => {
        events.emit("disconnected");
      });
      const parts: Buffer[] = [];
      client.addEventListener("message", ({ data }) => {
        if (!(data instanceof ArrayBuffer || data instanceof Uint8Array))
          throw new Error("Expected a binary frame");
        const frame = decodeFrame(data);
        if (!frame) throw new Error("Malformed node frame");
        const { type, streamId, payload } = frame;
        if (type === FRAME.CONTROL) {
          const welcome = {
            type: "welcome",
            version: PROTOCOL_VERSION,
            nodeId,
            kind: "desktop",
            nodeVersion: "1.8.0",
            sessionId: randomUUID(),
            ticketExp,
            services: ["tcp"],
            limits: {
              maxStreams: MAX_STREAMS,
              maxFramePayload: MAX_FRAME_PAYLOAD_BYTES,
              streamWindow: STREAM_WINDOW_BYTES,
              connectionWindow: CONNECTION_WINDOW_BYTES,
            },
          };
          client.send(
            encodeFrame(FRAME.CONTROL, 0, encodeJson(welcome)).buffer,
          );
        } else if (type === FRAME.OPEN) {
          streams.push(decodeJson(payload));
          client.send(encodeFrame(FRAME.OPEN_OK, streamId).buffer);
        } else if (type === FRAME.DATA) {
          parts.push(Buffer.from(payload));
        } else if (type === FRAME.END) {
          // A reply only after END exercises the TCP half-close in both directions.
          client.send(
            encodeFrame(FRAME.DATA, streamId, Buffer.concat(parts)).buffer,
          );
          client.send(encodeFrame(FRAME.END, streamId).buffer);
        }
      });
    }),
  );
  return { threadId, issued, streams, close, events };
}

describe("node tunnel forwarding", () => {
  it("delivers a response after the caller half-closes and labels the remote activity", async () => {
    const id = desktop(cli);
    const node = echoNode();
    const result = await forward(cli, id, 8080, node.close);
    expect(node.issued).toEqual([{ connectionId: id, services: ["tcp"] }]);
    expect(node.streams).toEqual([
      {
        target: "tcp://127.0.0.1:8080",
        threadId: node.threadId,
        threadTitle: "Preview",
        reason: "Preview service",
      },
    ]);
    expect(result.stderr).toContain("pipe closed:");
  });

  it.each([
    {
      status: 403,
      code: "REMOTE_DEVICE_ACCESS_REQUIRED",
      message: "Approve Studio first",
    },
    { status: 409, code: "HOST_OFFLINE", message: "Studio is offline" },
  ])(
    "surfaces $code before binding a listener",
    async ({ status, code, message }) => {
      const id = desktop(cli);
      cli.use(
        http.post(tickets, () => {
          return HttpResponse.json({ error: { code, message } }, { status });
        }),
      );
      // A busy port makes an out-of-order bind observable as the wrong error.
      await using busy = createServer();
      const result = await cli.runCli(pipe(id, await listen(busy)));
      expect(result.code).toBe(1);
      expect(result.stderr).toContain(message);
      expect(result.stderr).not.toContain("forwarding 127.0.0.1");
    },
  );

  it("disconnects an admitted node when another service owns the local port", async () => {
    const id = desktop(cli);
    const node = echoNode();
    const disconnected = once(node.events, "disconnected");
    await using owner = createServer((socket) => {
      socket.resume();
      socket.end("original service");
    });
    const port = await listen(owner);
    const result = await cli.runCli(pipe(id, port, 8080));
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("EADDRINUSE");
    expect(result.stderr).not.toContain("forwarding 127.0.0.1");
    await disconnected;
    expect(node.streams).toEqual([]);
    expect(await exchange(port)).toBe("original service");
  });
});
