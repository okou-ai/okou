import { runActivitySchema } from "@okouai/api-contracts/validators/run-diagnostics";
import { randomUUID } from "node:crypto";
import { EventEmitter, once } from "node:events";
import { rm } from "node:fs/promises";
import { createServer, type Socket } from "node:net";
import { localChannel } from "@okouai/core/node-tunnel/guest-relay";
import { http, HttpResponse } from "msw";
import { it, expect, vi } from "vitest";
import { agentContextFixture } from "../../../test/fixtures/agent-context";
import { testContext } from "../../../test/cli-context";
import { piContextService } from "../agent-context";
import { publishSandbox } from "../sandbox-node";
import { openCliTunnel } from "../tunnel";

const fixture = testContext();

// Replace the Runner helper process at its stdin/stdout boundary.
vi.mock("node:child_process", async (importOriginal) => {
  const original = await importOriginal<typeof import("node:child_process")>();
  return {
    ...original,
    spawn(file: string) {
      expect(file).toBe("/usr/local/bin/runner-rpc-client");
      return original.spawn(process.execPath, [
        "-e",
        `
        let input = "";
        process.stdin.on("data", chunk => input += chunk);
        process.stdin.on("end", () => {
          const { method, params } = JSON.parse(input);
          const data = method === "run.diagnostics" && params.live
            ? {connectors: ["axiom", "clerk", "axiom"]} : {};
          process.stdout.end(JSON.stringify({ type: "result", data }));
        });
      `,
      ]);
    },
  };
});

it("replays a visited computer and live connectors without a task summary", async ({
  onTestFinished,
}) => {
  const guest = await agentContextFixture();
  const run = guest.env.OKOU_RUN_ID;
  vi.stubEnv("OKOU_TOKEN", guest.env.OKOU_TOKEN);
  vi.stubEnv("OKOU_RUN_ACTIVITY", "1");
  const snapshots = new EventEmitter();
  const saved = once(snapshots, "saved");
  let writes = 0;
  const connectionId = randomUUID();
  const nodeId = randomUUID();
  const ticketExp = Math.floor(Date.now() / 1000) + 300;
  fixture.use(
    http.put(
      "https://api.okou.ai/api/node-tunnel/sandbox/activity",
      async ({ request }) => {
        writes++;
        const snapshot = runActivitySchema.parse(await request.json());
        if (snapshot.panel.connections.includes(connectionId))
          snapshots.emit("saved", snapshot);
        return HttpResponse.json({ saved: true });
      },
    ),
    http.post("https://api.okou.ai/api/node-tunnel/sandbox/activity", () => {
      return HttpResponse.json({ current: null });
    }),
    http.post("https://api.okou.ai/api/node-tunnel/tickets", () => {
      return HttpResponse.json({
        ticket: "ticket",
        ticketExp,
        nodeId,
        localPort: null,
      });
    }),
    http.post("https://api.okou.ai/api/node-tunnel/pipes", () => {
      return HttpResponse.json({
        mode: "tunnel",
        pipeId: randomUUID(),
        sub: "org_test:user_test",
        port: 1,
        exp: ticketExp,
        clientSig: "C".repeat(43),
        relayUrl: "wss://relay.example.com",
      });
    }),
  );
  const lifetime = new AbortController();
  const publishing = publishSandbox(
    {
      ports: [],
      context: piContextService(() => {
        return undefined;
      }),
      log: console.error,
      ready: () => {},
    },
    lifetime.signal,
  );
  const mux = createServer();
  const path = "/tmp/test-relay-" + run + ".sock";
  const sockets: Socket[] = [];
  onTestFinished(async () => {
    lifetime.abort();
    for (const socket of sockets) socket.destroy();
    mux.close();
    await publishing;
    await rm("/tmp/okou-computers-" + run, { recursive: true, force: true });
  });
  await guest.register();
  mux.listen(path);
  await once(mux, "listening");
  const welcome = async () => {
    const control: Socket = (await once(guest.node, "connection"))[0];
    sockets.push(control);
    const channel = localChannel(control);
    await channel.readHeader();
    const pending = once(mux, "connection");
    await channel.sendHeader({ path });
    const stream: Socket = (await pending)[0];
    sockets.push(stream);
    const peer = localChannel(stream);
    expect(await peer.readHeader()).toMatchObject({ type: "hello" });
    await peer.sendHeader({
      type: "welcome",
      version: 2,
      nodeId,
      kind: "gateway",
      nodeVersion: "1.8.0",
      services: ["tcp"],
      limits: { maxStreams: 128 },
      sessionId: "session",
      ticketExp,
    });
  };
  const [, tunnel] = await Promise.all([
    welcome(),
    openCliTunnel({ connectionId, services: ["tcp"] }),
  ]);
  tunnel.close("completed before opening the panel");
  expect(writes).toBe(0);
  const panel = {
    tasks: [],
    connectors: ["axiom", "clerk"],
    connections: [connectionId],
  };
  const viewer = guest.connect("T");
  expect((await viewer.next()).panel).toStrictEqual(panel);
  const closed = once(viewer.socket, "close");
  viewer.socket.end();
  await closed;
  const next = guest.connect("T");
  expect((await next.next()).panel).toStrictEqual(panel);
  expect((await saved)[0]).toStrictEqual({ panel });
  expect(writes).toBe(1);
  next.socket.destroy();
});
