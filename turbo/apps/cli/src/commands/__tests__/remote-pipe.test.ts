import { randomBytes, randomUUID } from "node:crypto";
import { EventEmitter, once } from "node:events";
import { createServer } from "node:net";
import { desktopShellContract } from "@okouai/api-contracts/contracts/desktop-shell";
import { http, HttpResponse, ws } from "msw";
import { describe, expect, it, onTestFinished, vi } from "vitest";
import {
  decodeFrame,
  decodeOpenRequest,
  encodeFrame,
  FRAME,
} from "../../lib/pipe/frames";
import { testContext } from "../../test/cli-context";
import { capturedRunToken } from "../../test/fixtures/captured-run-token";
import {
  desktop,
  exchange,
  forward,
  listen,
  pipe,
  tickets,
} from "./forwarding";

const cli = testContext();
const grants = "https://api.okou.ai/api/computer-use/shell/pipes";

// A pre-tunnel device can pair immediately, stay offline until a wake, or
// refuse the grant. Only the external relay and HTTP endpoints are simulated.
function legacyPeer(mode: "paired" | "waiting" | "denied" | "old API") {
  const id = desktop(cli);
  const relayUrl = "wss://relay.example.test";
  vi.stubEnv("OKOU_PIPE_RELAY_URL", relayUrl);
  const relay = ws.link(relayUrl + "/v1/pipes/*");
  const requests: unknown[] = [];
  const wakes: unknown[] = [];
  const opened: unknown[] = [];
  const control = new EventEmitter();
  const connections: URL[] = [];
  const grant = {
    exp: Math.floor(Date.now() / 1000) + 300,
    pipeId: randomBytes(32).toString("base64url"),
    clientSig: randomBytes(32).toString("base64url"),
    hostSig: randomBytes(32).toString("base64url"),
    sub: "org:member",
    wakeMode: "direct",
    relayUrl,
  };
  function finish() {
    for (const peer of relay.clients) {
      // A terminal relay close must stop the command without reconnecting.
      peer.close(4409, "Replaced by another connection");
    }
  }
  onTestFinished(() => {
    for (const peer of relay.clients) peer.close(1000);
  });
  cli.use(
    http.post(tickets, async ({ request }) => {
      requests.push(await request.json());
      if (mode === "old API")
        return HttpResponse.json({ error: "Not found" }, { status: 404 });
      return HttpResponse.json(
        {
          error: {
            code: "NODE_TUNNEL_UNSUPPORTED",
            message: "Upgrade required",
          },
        },
        { status: 409 },
      );
    }),
    http.post(grants, async ({ request }) => {
      const body = desktopShellContract.createPipe.body.parse(
        await request.json(),
      );
      requests.push(body);
      if (mode === "denied")
        return HttpResponse.json(
          { error: { code: "FORBIDDEN", message: "Forwarding disabled" } },
          { status: 403 },
        );
      return HttpResponse.json({ ...grant, port: body.port });
    }),
    http.post(grants + "/wake", async ({ request }) => {
      wakes.push(await request.json());
      return HttpResponse.json(
        {
          error: {
            code: "FORBIDDEN",
            message: "Access revoked during pairing",
          },
        },
        { status: 403 },
      );
    }),
    relay.addEventListener("connection", ({ client }) => {
      connections.push(new URL(client.url));
      let paired = false;
      client.addEventListener("message", ({ data }) => {
        if (data === "ping") {
          client.send("pong");
          if (!paired && mode !== "waiting") {
            paired = true;
            client.send(JSON.stringify({ type: "paired" }));
          }
          return;
        }
        if (typeof data === "string") {
          control.emit("message", JSON.parse(data));
          finish();
          return;
        }
        if (!(data instanceof ArrayBuffer || data instanceof Uint8Array))
          throw new Error("Expected a binary relay message");
        const frame = decodeFrame(data);
        if (!frame) throw new Error("Malformed peer frame");
        if (frame.type === FRAME.OPEN) {
          opened.push(decodeOpenRequest(frame.payload));
          client.send(
            Uint8Array.from(encodeFrame(FRAME.OPEN_OK, frame.streamId)).buffer,
          );
        } else if (
          frame.type === FRAME.RESUME ||
          frame.type === FRAME.DATA ||
          frame.type === FRAME.END
        ) {
          // Each side sends one opening frame. Echoing the later frames also
          // preserves the independent sender's sequence numbers.
          client.send(Uint8Array.from(new Uint8Array(data)).buffer);
        }
      });
    }),
  );
  return { id, requests, wakes, connections, control, opened, finish, grant };
}

describe("remote port forwarding", () => {
  it("advertises remote to shell users but hides it from unrelated capabilities", async () => {
    for (const capability of [
      "computer-use:shell:write",
      "computer-use:write",
    ]) {
      vi.stubEnv("OKOU_TOKEN", capturedRunToken([capability]));
      const help = await cli.runCli(["--help"]);
      expect(/^\s+remote\b/m.test(help.stdout)).toBe(
        capability === "computer-use:shell:write",
      );
    }
  });

  it("rejects zero, overflow and non-numeric target ports before device discovery", async () => {
    const id = randomUUID();
    const errors: string[] = [];
    using _parser = vi
      .spyOn(process.stderr, "write")
      .mockImplementation((chunk) => {
        errors.push(String(chunk));
        return true;
      });
    for (const args of [
      pipe(id, 0),
      pipe(id, 65536),
      [...pipe(id, 8080), "--remote-port", "invalid"],
    ]) {
      const result = await cli.runCli(args);
      expect(result.code).toBe(1);
      expect(errors.splice(0).join("")).toContain(
        "Expected a TCP port from 1 to 65535",
      );
    }
  });

  it("pairs on the signed relay and restores signal handling after a TCP exchange", async () => {
    const peer = legacyPeer("paired");
    const interrupts = process.listeners("SIGINT");
    const stops = process.listeners("SIGTERM");
    const result = await forward(cli, peer.id, 8081, peer.finish);
    expect(result.stderr).toContain(
      "pipe closed: Replaced by another connection",
    );
    expect(peer.requests).toEqual([
      { connectionId: peer.id, services: ["tcp"] },
      { hostId: peer.id, port: 8081, mode: "forward" },
    ]);
    expect(peer.connections).toHaveLength(1);
    const [connection] = peer.connections;
    expect(connection?.pathname).toBe("/v1/pipes/" + peer.grant.pipeId);
    expect(Object.fromEntries(connection?.searchParams ?? [])).toMatchObject({
      role: "client",
      port: "8081",
      sub: peer.grant.sub,
      exp: String(peer.grant.exp),
      sig: peer.grant.clientSig,
    });
    expect(peer.opened).toMatchObject([
      { port: 8081, reason: "Preview service" },
    ]);
    expect(process.listeners("SIGINT")).toEqual(interrupts);
    expect(process.listeners("SIGTERM")).toEqual(stops);
  });

  it("falls back on a missing ticket route and defaults the target to the requested port", async () => {
    const peer = legacyPeer("old API");
    const { port } = await forward(cli, peer.id, undefined, peer.finish);
    expect(peer.requests).toEqual([
      { connectionId: peer.id, services: ["tcp"] },
      { hostId: peer.id, port, mode: "forward" },
    ]);
  });

  it("terminates pairing when the next direct wake reports revoked access", async () => {
    const peer = legacyPeer("waiting");
    const result = await cli.runCli(pipe(peer.id, 8082));
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("Access revoked during pairing");
    expect(peer.wakes).toMatchObject([
      {
        hostId: peer.id,
        port: 8082,
        pipeId: peer.grant.pipeId,
        mode: "forward",
      },
    ]);
  });

  it("closes a paired relay without taking over another listener", async () => {
    const peer = legacyPeer("paired");
    await using owner = createServer((socket) => {
      socket.resume();
      socket.end("existing service");
    });
    const port = await listen(owner);
    const closed = once(peer.control, "message");
    const result = await cli.runCli(pipe(peer.id, port));
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("EADDRINUSE");
    expect(await closed).toEqual([
      { type: "close", reason: "Could not bind local forward port" },
    ]);
    expect(await exchange(port)).toBe("existing service");
  });

  it("does not connect or wake the host after a refused grant", async () => {
    const peer = legacyPeer("denied");
    const result = await cli.runCli(pipe(peer.id, 8083));
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("Forwarding disabled");
    expect(peer.wakes).toEqual([]);
    expect(peer.connections).toEqual([]);
  });
});
