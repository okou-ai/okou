import { randomUUID } from "node:crypto";
import { EventEmitter, once } from "node:events";
import { createServer } from "node:net";
import { TestNode } from "@okouai/core/node-tunnel/__tests__/test-node";
import { PROTOCOL_VERSION } from "@okouai/core/node-tunnel/frames";
import { MAX_STREAMS } from "@okouai/core/node-tunnel/links";
import { http, HttpResponse, ws } from "msw";
import { describe, it, expect, onTestFinished, vi } from "vitest";
import { testContext } from "../../test/cli-context";
import {
  desktop,
  exchange,
  forward,
  listen,
  pipe,
  tickets,
  relayGrant,
} from "./forwarding";

const cli = testContext();

function echoNode(resources = false) {
  const relayUrl = "wss://pipe.okou.test";
  const link = ws.link(`${relayUrl}/*`);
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
        localPort: null,
      });
    }),
    relayGrant(relayUrl),
    link.addEventListener("connection", ({ client }) => {
      client.send(JSON.stringify({ type: "paired" }));
      const node = new TestNode(
        (bytes) => {
          client.send(bytes.buffer);
        },
        {
          control: () => {
            return {
              type: "welcome",
              version: PROTOCOL_VERSION,
              nodeId,
              kind: "desktop",
              nodeVersion: "1.8.0",
              sessionId: randomUUID(),
              ticketExp,
              services: resources ? ["svc:resources"] : ["tcp"],
              limits: { maxStreams: MAX_STREAMS },
            };
          },
          async open(stream, request) {
            streams.push(request);
            await stream.accept();
            const { readable, writable } = stream.body();
            const payload = await new Response(readable).blob();
            if (resources) {
              const text = await payload.text();
              expect(text).toContain("GET /v1/resources HTTP/1.1");
              expect(text).toContain("Bearer studio-ticket");
              const reply = new Blob([
                'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{"cores":16}',
              ]);
              await reply.stream().pipeTo(writable);
              return;
            }
            await payload.stream().pipeTo(writable);
          },
        },
      );
      client.addEventListener("close", () => {
        node.onTransportClosed();
        events.emit("disconnected");
      });
      client.addEventListener("message", ({ data }) => {
        if (typeof data === "string") {
          if (data === "ping") client.send("pong");
          return;
        }
        if (!(data instanceof ArrayBuffer || data instanceof Uint8Array))
          throw new Error("Expected binary tunnel data");
        node.onData(new Uint8Array(data));
      });
    }),
  );
  return { threadId, issued, streams, close, events };
}

describe("remote resources", () => {
  it("requests just a resource ticket for a snapshot", async () => {
    const id = desktop(cli, "allow");
    const node = echoNode(true);
    const result = await cli.runCli([
      "remote",
      "resources",
      "--connection-id",
      id,
      "--reason",
      "Check available memory",
      "--json",
    ]);
    expect(result.code).toBe(0);
    expect(JSON.parse(result.stdout)).toEqual({ cores: 16 });
    expect(node.issued).toEqual([
      { connectionId: id, services: ["svc:resources"] },
    ]);
  });
  it("respects the resources denial even if other access is active", async () => {
    const id = desktop(cli, "deny");
    const result = await cli.runCli([
      "remote",
      "resources",
      "--connection-id",
      id,
      "--reason",
      "Check available memory",
    ]);
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("resources is unavailable or denied");
  });
});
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
    expect(result.stderr).toContain("computer 127.0.0.1:8080");
    expect(result.stderr).toContain("pipe closed:");
  });

  it.each([
    ["192.0.2.42", "192.0.2.42"],
    ["printer.local", "printer.local"],
    ["2001:db8::1", "[2001:db8::1]"],
  ])(
    "forwards to %s through the node with the TCP grant",
    async (host, address) => {
      const id = desktop(cli);
      const node = echoNode();
      const result = await forward(cli, id, 80, node.close, host);
      expect(node.issued).toEqual([{ connectionId: id, services: ["tcp"] }]);
      expect(node.streams).toMatchObject([{ target: `tcp://${address}:80` }]);
      expect(result.stderr).toContain(`computer ${address}:80`);
    },
  );

  it("rejects a URL instead of treating its authority as the destination", async () => {
    // Commander writes option parsing errors directly to stderr.
    let diagnostic = "";
    using _stderr = vi
      .spyOn(process.stderr, "write")
      .mockImplementation((chunk) => {
        diagnostic += String(chunk);
        return true;
      });
    const result = await cli.runCli([
      ...pipe(randomUUID(), 8080),
      "--remote-host",
      "http://host/path",
    ]);
    expect(result.code).not.toBe(0);
    expect(diagnostic).toContain("--remote-host");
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
