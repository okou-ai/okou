import { randomUUID } from "node:crypto";

import { createServer } from "node:net";
import { guestStreams } from "../../test/fixtures/guest-streams";
import { capturedRunToken } from "../../test/fixtures/captured-run-token";
import { MAX_STREAMS } from "@okouai/core/node-tunnel/protocol";
import { http, HttpResponse } from "msw";
import { describe, it, expect, vi, onTestFinished } from "vitest";
import { testContext } from "../../test/cli-context";
import {
  desktop,
  exchange,
  forward,
  listen,
  pipe,
  tickets,
  target,
  endpointId,
} from "./forwarding";

import { serveRemoteDaemon } from "../../lib/remote/daemon";
import { openCliTunnel } from "../../lib/remote/tunnel";
const cli = testContext();

async function echoNode(connectionId: string, resources = false) {
  vi.stubEnv("TMPDIR", await cli.directory());
  const service = resources ? "control" : "network";
  const runId = randomUUID();
  vi.stubEnv(
    "OKOU_TOKEN",
    capturedRunToken(["computer-use:shell:write"], runId),
  );
  const nodeId = randomUUID();
  const threadId = randomUUID();
  const ticketExp = Math.floor(Date.now() / 1000) + 300;

  const issued: unknown[] = [];
  const streams: unknown[] = [];
  cli.use(
    http.post(tickets, async ({ request }) => {
      issued.push(await request.json());
      return HttpResponse.json({
        target: target(nodeId),
        service,
        ticket: "studio-ticket",
        ticketExp,
        threadId,
        threadTitle: "Preview",
      });
    }),
  );
  const node = guestStreams(runId, {
    control: (request) => {
      expect(request.ticket).toBe("studio-ticket");
      return {
        type: "welcome",
        version: 3,
        endpointId,
        nodeId,
        kind: "desktop",
        nodeVersion: "1.8.0",
        sessionId: randomUUID(),
        ticketExp,
        services: ["svc:" + service],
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
        const reply = new Blob([
          'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{"cores":16}',
        ]);
        await reply.stream().pipeTo(writable);
        return;
      }
      await payload.stream().pipeTo(writable);
    },
  });

  const close = () => {
    return node.close();
  };
  const tunnel = await openCliTunnel({
    connectionId,
    service,
    services: resources ? ["svc:resources"] : ["tcp"],
  });
  const daemon = await serveRemoteDaemon(connectionId, tunnel, service);
  onTestFinished(async () => {
    tunnel.close("done");
    await daemon.close();
  });
  return { threadId, issued, streams, close };
}

describe("remote resources", () => {
  it("requests just a resource ticket for a snapshot", async () => {
    const id = desktop(cli, "allow");
    const node = await echoNode(id, true);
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
    expect(result.stderr).toContain("control access is denied");
  });
});
describe("node tunnel forwarding", () => {
  it("delivers a response after the caller half-closes and labels the remote activity", async () => {
    const id = desktop(cli);
    const node = await echoNode(id);
    const result = await forward(cli, id, 8080, node.close);
    expect(node.issued).toEqual([{ connectionId: id, services: ["tcp"] }]);
    expect(node.streams).toEqual([
      {
        target: "svc:network",
        operation: "tcp",
        address: "127.0.0.1:8080",
        threadId: node.threadId,
        threadTitle: "Preview",
        reason: "Preview service",
      },
    ]);
    expect(result.stderr).toContain("computer 127.0.0.1:8080");
  });

  it.each([
    ["192.0.2.42", "192.0.2.42"],
    ["printer.local", "printer.local"],
    ["2001:db8::1", "[2001:db8::1]"],
  ])(
    "forwards to %s through the node with the TCP grant",
    async (host, address) => {
      const id = desktop(cli);
      const node = await echoNode(id);
      const result = await forward(cli, id, 80, node.close, host);
      expect(node.issued).toEqual([{ connectionId: id, services: ["tcp"] }]);
      expect(node.streams).toMatchObject([
        { target: "svc:network", operation: "tcp", address: `${address}:80` },
      ]);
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
      await expect(
        openCliTunnel({
          connectionId: id,
          services: ["tcp"],
          service: "network",
        }),
      ).rejects.toThrow(message);
    },
  );

  it("leaves an existing listener in place when the local port is taken", async () => {
    const id = desktop(cli);
    const node = await echoNode(id);

    await using owner = createServer((socket) => {
      socket.resume();
      socket.end("original service");
    });
    const port = await listen(owner);
    const result = await cli.runCli(pipe(id, port, 8080));
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("EADDRINUSE");
    expect(result.stderr).not.toContain("forwarding 127.0.0.1");

    expect(node.streams).toEqual([]);
    expect(await exchange(port)).toBe("original service");
  });
});
