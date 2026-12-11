import type { AddressInfo } from "node:net";
import {
  FRAME,
  decodeFrame,
  encodeFrame,
  encodeJson,
  encodeUint32,
} from "@okouai/core/node-tunnel/frames";
import { http, HttpResponse, ws } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { WebSocketServer } from "ws";
import { server } from "../../../mocks/server";
import { openCliTunnel, type CliTunnel } from "../tunnel";

const TICKETS_URL = "http://localhost:3000/api/node-tunnel/tickets";
const PIPES_URL = "http://localhost:3000/api/node-tunnel/pipes";
const CONNECTION_ID = "11111111-1111-4111-8111-111111111111";
const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
// Short stand-in for the production windows, which are seconds long.
const MISSED_WAKE_WINDOW_MS = 100;
// Outlasts the test, so an attempt with this window is never abandoned.
const OPEN_WINDOW_MS = 30_000;

const WELCOME = {
  type: "welcome",
  version: 1,
  nodeId: NODE_ID,
  kind: "desktop",
  nodeVersion: "1.8.0",
  services: ["tcp"],
  limits: {
    maxStreams: 128,
    maxFramePayload: 65_536,
    streamWindow: 4_194_304,
    connectionWindow: 4_194_304,
  },
  sessionId: "session",
  ticketExp: Math.floor(Date.now() / 1000) + 300,
};

/**
 * Pipe relay with the node end built in. The node joins only the pipes in
 * `answered`, where it resumes the link and answers hello with `helloReply`.
 * On any other pipe the client waits for a peer that never comes, as it does
 * after a wake the node missed.
 */
async function startRelay(
  answered: readonly string[],
  helloReply: unknown = WELCOME,
) {
  const wss = new WebSocketServer({ host: "127.0.0.1", port: 0 });
  const closes: Array<Promise<void>> = [];
  wss.on("connection", (socket, request) => {
    closes.push(
      new Promise<void>((resolve) => {
        socket.once("close", () => {
          resolve();
        });
      }),
    );
    const { pathname } = new URL(request.url ?? "/", "http://relay");
    if (!answered.includes(pathname.replace("/v1/pipes/", ""))) return;
    socket.on("message", (data: Buffer, isBinary: boolean) => {
      // Text is the relay heartbeat; the node only has to answer hello.
      if (!isBinary) return;
      if (decodeFrame(new Uint8Array(data))?.type !== FRAME.CONTROL) return;
      socket.send(encodeFrame(FRAME.CONTROL, 0, encodeJson(helloReply)));
    });
    socket.send(JSON.stringify({ type: "paired" }));
    socket.send(encodeFrame(FRAME.RESUME, 0, encodeUint32(0)));
  });
  await new Promise<void>((resolve) => {
    wss.once("listening", resolve);
  });
  return {
    url: `ws://127.0.0.1:${(wss.address() as AddressInfo).port}`,
    /** Resolves once every socket the relay accepted has closed. */
    drained: async () => {
      await Promise.all(closes);
    },
    close: () => {
      for (const client of wss.clients) client.terminate();
      wss.close();
    },
  };
}

describe("node tunnel over the relay", () => {
  let relay: Awaited<ReturnType<typeof startRelay>> | null = null;
  let tunnel: CliTunnel | null = null;

  /**
   * Points the API at the relay. Pipe request `n` is granted `pipe-<n>`;
   * requests from `refusedFrom` on are refused instead.
   */
  function grantPipes(relayUrl: string, refusedFrom = Infinity) {
    const pipeRequests: unknown[] = [];
    server.use(
      ws
        .link(`${relayUrl}/*`)
        .addEventListener("connection", ({ server: target }) => {
          target.connect();
        }),
      http.post(TICKETS_URL, () => {
        return HttpResponse.json({
          ticket: "ticket",
          ticketExp: Math.floor(Date.now() / 1000) + 300,
          nodeId: NODE_ID,
          localPort: null,
        });
      }),
      http.post(PIPES_URL, async ({ request }) => {
        pipeRequests.push(await request.json());
        if (pipeRequests.length >= refusedFrom) {
          return HttpResponse.json(
            { error: { code: "FORBIDDEN", message: "Device access revoked" } },
            { status: 403 },
          );
        }
        return HttpResponse.json({
          mode: "tunnel",
          pipeId: `pipe-${pipeRequests.length}`,
          sub: "org_test:user_test",
          port: 1,
          exp: Math.floor(Date.now() / 1000) + 300,
          clientSig: "C".repeat(43),
          relayUrl,
        });
      }),
    );
    return pipeRequests;
  }

  beforeEach(() => {
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  });

  afterEach(() => {
    tunnel?.close("test cleanup");
    tunnel = null;
    relay?.close();
    relay = null;
    vi.unstubAllEnvs();
  });

  it("wakes the node again with a fresh pipe when a wake goes unanswered", async () => {
    relay = await startRelay(["pipe-2"]);
    const pipeRequests = grantPipes(relay.url);
    const logs: string[] = [];

    tunnel = await openCliTunnel({
      connectionId: CONNECTION_ID,
      services: ["tcp"],
      log: (message) => {
        logs.push(message);
      },
      relayWindowsMs: [MISSED_WAKE_WINDOW_MS, OPEN_WINDOW_MS],
    });

    expect(tunnel?.session.welcome.nodeId).toBe(NODE_ID);
    expect(pipeRequests).toStrictEqual([
      { connectionId: CONNECTION_ID },
      { connectionId: CONNECTION_ID },
    ]);
    expect(logs).toStrictEqual([
      expect.stringContaining("waking it again (attempt 2 of 2)"),
    ]);
    // The abandoned attempt left no socket on the relay: once the session
    // closes, nothing is connected.
    tunnel?.close("test done");
    await relay.drained();
  });

  it("fails with the API error when a later pipe request is refused", async () => {
    relay = await startRelay([]);
    const pipeRequests = grantPipes(relay.url, 2);

    await expect(
      openCliTunnel({
        connectionId: CONNECTION_ID,
        services: ["tcp"],
        relayWindowsMs: [
          MISSED_WAKE_WINDOW_MS,
          MISSED_WAKE_WINDOW_MS,
          OPEN_WINDOW_MS,
        ],
      }),
    ).rejects.toMatchObject({
      message: "Device access revoked",
      code: "FORBIDDEN",
      status: 403,
    });
    // The refusal ended the open: the third window never asked for a pipe.
    expect(pipeRequests).toHaveLength(2);
    await relay.drained();
  });

  it("fails at once when the node rejects the handshake", async () => {
    relay = await startRelay(["pipe-1", "pipe-2"], {
      type: "error",
      code: "ticket_expired",
      message: "The ticket expired",
    });
    const pipeRequests = grantPipes(relay.url);

    await expect(
      openCliTunnel({
        connectionId: CONNECTION_ID,
        services: ["tcp"],
        relayWindowsMs: [OPEN_WINDOW_MS, OPEN_WINDOW_MS],
      }),
    ).rejects.toMatchObject({
      message: "The ticket expired",
      code: "ticket_expired",
    });
    // Another wake would get the same answer, so none was sent.
    expect(pipeRequests).toHaveLength(1);
    await relay.drained();
  });

  it("fails after the last window when the node never answers", async () => {
    relay = await startRelay([]);
    const pipeRequests = grantPipes(relay.url);

    await expect(
      openCliTunnel({
        connectionId: CONNECTION_ID,
        services: ["tcp"],
        relayWindowsMs: [MISSED_WAKE_WINDOW_MS, MISSED_WAKE_WINDOW_MS],
      }),
    ).rejects.toThrow("The node did not connect to the relay");
    expect(pipeRequests).toHaveLength(2);
    await relay.drained();
  });
});
