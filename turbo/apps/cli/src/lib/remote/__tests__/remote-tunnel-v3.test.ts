import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { rm } from "node:fs/promises";
import { createConnection } from "node:net";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type {
  NodeTunnelSession,
  NodeTunnelWelcome,
} from "@okouai/core/node-tunnel/session";
import type { IrohV3Dial } from "@okouai/core/node-tunnel/v3/local";
import { server } from "../../../mocks/server";
import { testContext } from "../../../test/cli-context";
import { guestStreams } from "../../../test/fixtures/guest-streams";
import { deferred } from "../../../test-fixtures/ably-realtime";
import {
  daemonKey,
  pingDaemon,
  requestDaemon,
  serveRemoteDaemon,
} from "../daemon";
import { openCliTunnel, openThreadTunnel, type CliTunnel } from "../tunnel";
import { daemonSocketPath } from "../paths";

const cli = testContext();
const BASE_URL = "http://localhost:3000";
const CONNECT_V3_URL = `${BASE_URL}/api/node-tunnel/v3/connect`;
const DEVICE_ID = "11111111-1111-4111-8111-111111111111";
const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const ENDPOINT_ID = "a".repeat(64);
const SOURCE_RUN_ID = "22222222-2222-4222-8222-222222222222";
const TARGET_RUN_ID = "33333333-3333-4333-8333-333333333333";

function makeFakeSession(
  services: string[],
  kind: NodeTunnelWelcome["kind"] = "standalone",
  ticketExp = Math.floor(Date.now() / 1000) + 300,
): NodeTunnelSession {
  let resolveClosed!: (reason: string) => void;
  const closed = new Promise<string>((resolve) => {
    resolveClosed = resolve;
  });
  return {
    welcome: {
      version: 3,
      nodeId: NODE_ID,
      kind,
      nodeVersion: "1.27.0",
      services,
      limits: { maxStreams: 128 },
      sessionId: "v3-session-1",
      ticketExp,
      endpointId: ENDPOINT_ID,
      transportPath: "direct",
    },
    closed,
    openStream: vi.fn(),
    reauth: vi.fn().mockResolvedValue(undefined),
    close(reason = "closed") {
      resolveClosed(reason);
    },
  };
}

function makeSandboxToken(runId: string): string {
  const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
    "base64url",
  );
  const payload = Buffer.from(
    JSON.stringify({
      scope: "okou",
      userId: "user_test",
      orgId: "org_test",
      runId,
      capabilities: ["sandbox-node:publish"],
      iat: 0,
      exp: 4_102_444_800,
    }),
  ).toString("base64url");
  return `vm0_sandbox_${header}.${payload}.sig`;
}

describe("CLI Tunnel v3 native QUIC", () => {
  let tunnel: CliTunnel | null = null;

  beforeEach(() => {
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", BASE_URL);
  });

  afterEach(() => {
    tunnel?.close("test cleanup");
    tunnel = null;
    vi.unstubAllEnvs();
  });

  it("dials native Tunnel v3 directly", async () => {
    const ticketExp = Math.floor(Date.now() / 1000) + 300;
    server.use(
      http.post(CONNECT_V3_URL, () => {
        return HttpResponse.json({
          service: "control",
          ticket: "v3-eid-bound-ticket",
          ticketExp,
          target: {
            nodeId: NODE_ID,
            endpointId: ENDPOINT_ID,
            relayUrls: ["https://wnam.relay.okou.site"],
            relayToken: "okr1.cli-payload.sig",
            directAddrs: ["192.168.1.50:51820"],
          },
        });
      }),
    );

    const dialV3 = vi
      .fn<IrohV3Dial>()
      .mockResolvedValue(makeFakeSession(["svc:control"]));

    tunnel = await openCliTunnel({
      service: "control",
      deviceId: DEVICE_ID,
      services: ["svc:exec", "svc:fs", "svc:meta", "svc:resources"],
      dialV3,
    });

    expect(dialV3).toHaveBeenCalledTimes(1);
    expect(dialV3).toHaveBeenCalledWith(
      expect.objectContaining({
        ticket: "v3-eid-bound-ticket",
        expectedNodeId: NODE_ID,
        target: {
          nodeId: NODE_ID,
          endpointId: ENDPOINT_ID,
          relayUrls: ["https://wnam.relay.okou.site"],
          relayToken: "okr1.cli-payload.sig",
          directAddrs: ["192.168.1.50:51820"],
        },
      }),
    );
  });

  function transferTickets(expiry: number) {
    const grants: unknown[] = [];
    cli.use(
      http.post(CONNECT_V3_URL, async ({ request }) => {
        const { searchParams } = new URL(request.url);
        grants.push([
          searchParams.get("service"),
          searchParams.get("renewEndpoint"),
          await request.json(),
        ]);
        return HttpResponse.json({
          service: "control",
          ticket: `ticket-${grants.length}`,
          ticketExp: expiry,
          threadTitle: "Copy",
          target: {
            nodeId: NODE_ID,
            endpointId: ENDPOINT_ID,
            relayUrls: [],
            directAddrs: ["127.0.0.1:9000"],
          },
        });
      }),
    );
    return grants;
  }

  it.for([
    ["fs", "svc:fs"],
    ["rsync", "svc:exec"],
  ] as const)(
    "retires the %s daemon after one scoped ticket",
    async ([service, operation], { onTestFinished }) => {
      const runId = randomUUID();
      onTestFinished(async () => {
        await rm("/tmp/okou-computers-" + runId, {
          recursive: true,
          force: true,
        });
      });
      vi.stubEnv("TMPDIR", await cli.directory());
      vi.stubEnv("OKOU_TOKEN", makeSandboxToken(runId));
      const expiry = Math.floor(Date.now() / 1000) + 3;
      const grants = transferTickets(expiry);
      guestStreams(runId, {
        control() {
          return {
            type: "welcome",
            ...makeFakeSession(["svc:control"], "standalone", expiry).welcome,
          };
        },
      });
      const command = cli.runCli(["remote", "__daemon", DEVICE_ID, service]);
      const path = daemonSocketPath(await daemonKey(DEVICE_ID, service));
      await expect
        .poll(() => {
          return pingDaemon(path);
        })
        .toBe(true);
      const result = await command;
      expect(result.code, result.stderr).toBe(0);
      expect(await pingDaemon(path)).toBe(false);
      expect(grants).toEqual([
        ["control", null, { deviceId: DEVICE_ID, services: [operation] }],
      ]);
    },
  );

  it("checks each file handshake and drains admitted streams through their final receipt at expiry", async ({
    onTestFinished,
  }) => {
    vi.stubEnv("TMPDIR", await cli.directory());
    expect(await daemonKey(DEVICE_ID, "fs")).not.toBe(
      await daemonKey(DEVICE_ID, "control"),
    );
    const features: string[] = [];
    const cancelled: number[] = [];
    const released: number[] = [];
    let activeDirect = 0;
    const reserveDirectStream = vi.fn((target: string) => {
      expect(target).toBe("svc:fs");
      activeDirect += 1;
      const idx = activeDirect;
      return {
        socketPath: "/tmp/mock-streams.sock",
        openHeader: { target: "svc:control", operation: "fs" },
        cancel(id: number) {
          cancelled.push(id);
        },
        release() {
          released.push(idx);
        },
      };
    });
    const session = makeFakeSession(["svc:control"]);
    const expiry = session.welcome.ticketExp;
    const grants = transferTickets(expiry);
    tunnel = await openCliTunnel({
      service: "control",
      deviceId: DEVICE_ID,
      services: ["svc:fs"],
      dialV3: vi.fn<IrohV3Dial>().mockResolvedValue({
        ...session,
        welcome: { ...session.welcome, fsFeatures: features },
        reserveDirectStream,
      }),
    });
    const daemon = await serveRemoteDaemon(DEVICE_ID, tunnel, "fs");
    onTestFinished(daemon.close);
    async function connect(protocol: string) {
      const client = createConnection(daemon.socketPath);
      client.write(JSON.stringify({ type: "tree", protocol }) + "\n");
      const [line] = await once(client, "data");
      return { client, reply: JSON.parse(String(line)) as unknown };
    }
    const protocol = "okou-tree/1";
    for (const version of ["old", protocol]) {
      const { client, reply } = await connect(version);
      client.destroy();
      expect(reply).toMatchObject({ ok: false });
    }
    expect(session.openStream).not.toHaveBeenCalled();
    expect(reserveDirectStream).not.toHaveBeenCalled();
    features.push("tree");
    const deadline = expiry * 1000;
    using clock = vi.spyOn(Date, "now").mockReturnValue(deadline - 500);
    const first = await connect(protocol);
    const second = await connect(protocol);
    clock.mockReturnValue(deadline);
    const expired = await connect(protocol);
    expired.client.destroy();
    expect(expired.reply).toEqual({
      ok: false,
      error: "Tunnel ticket expired",
    });
    for (const { reply } of [first, second]) {
      expect(reply).toEqual({
        ok: true,
        protocol,
        streamSocket: "/tmp/mock-streams.sock",
        openHeader: { target: "svc:control", operation: "fs" },
        threadTitle: "Copy",
      });
    }
    // First transfer completes cleanly (stream_id = 11, marker = 1) -> no cancel.
    const doneFrame = Buffer.alloc(5);
    doneFrame.writeUInt32BE(11, 0);
    doneFrame[4] = 1;
    first.client.end(doneFrame);
    // Second transfer drops after registering stream_id = 22 without 0x01 -> cancelled.
    const abortedFrame = Buffer.alloc(4);
    abortedFrame.writeUInt32BE(22, 0);
    second.client.end(abortedFrame);

    await session.closed;
    expect(cancelled).toEqual([22]);
    expect(released).toHaveLength(2);
    expect(grants).toHaveLength(1);
    expect(reserveDirectStream).toHaveBeenCalledTimes(2);
    expect(session.openStream).not.toHaveBeenCalled();
  });

  it("stops renewing when the node confirms the same temporary access deadline", async ({
    onTestFinished,
  }) => {
    vi.stubEnv("TMPDIR", await cli.directory());
    const expiry = Math.floor(Date.now() / 1000) + 3;
    const session = makeFakeSession(["svc:control"], "standalone", expiry);
    let grants = 0;
    server.use(
      http.post(CONNECT_V3_URL, () => {
        grants += 1;
        return HttpResponse.json({
          service: "control",
          ticket: `ticket-${grants}`,
          ticketExp: expiry,
          target: {
            nodeId: NODE_ID,
            endpointId: ENDPOINT_ID,
            relayUrls: [],
            directAddrs: ["127.0.0.1:9000"],
          },
        });
      }),
    );
    tunnel = await openCliTunnel({
      service: "control",
      deviceId: DEVICE_ID,
      services: ["svc:exec"],
      dialV3: vi.fn<IrohV3Dial>().mockResolvedValue(session),
    });

    const daemon = await serveRemoteDaemon(DEVICE_ID, tunnel, "control");
    onTestFinished(daemon.close);
    expect(await pingDaemon(daemon.socketPath)).toBe(true);
    await session.closed;
    expect(await pingDaemon(daemon.socketPath)).toBe(false);
    expect(session.reauth).toHaveBeenCalledWith("ticket-2");
    expect(grants).toBe(2);
  });

  it.each(["svc:exec", "svc:chrome"] as const)(
    "stops renewal for %s on denial and releases Chrome immediately",
    async (service) => {
      const session = makeFakeSession(
        ["svc:control"],
        service === "svc:chrome" ? "desktop" : "standalone",
        Math.floor(Date.now() / 1000) + 61,
      );
      const log = vi.fn();
      let grants = 0;
      server.use(
        http.post(CONNECT_V3_URL, () => {
          grants += 1;
          return HttpResponse.json({
            service: "control",
            ticket: `ticket-${grants}`,
            ticketExp: Math.floor(Date.now() / 1000) + 61,
            target: {
              nodeId: NODE_ID,
              endpointId: ENDPOINT_ID,
              relayUrls: ["https://wnam.relay.okou.site"],
              relayToken: "okr1.cli-payload.sig",
              directAddrs: [],
            },
          });
        }),
      );
      vi.mocked(session.reauth).mockRejectedValue(new Error("access denied"));
      tunnel = await openCliTunnel({
        service: "control",
        deviceId: DEVICE_ID,
        services: [service],
        dialV3: vi.fn<IrohV3Dial>().mockResolvedValue(session),
        log,
      });

      await vi.waitFor(
        () => {
          expect(log).toHaveBeenCalledWith(
            expect.stringContaining("access denied"),
          );
        },
        { timeout: 3000 },
      );
      expect(session.reauth).toHaveBeenCalledWith("ticket-2");
      expect(grants).toBe(2);
      if (service === "svc:chrome") {
        await expect(session.closed).resolves.toBe(
          "Chrome authorization ended",
        );
      } else {
        session.close("Command finished");
        await expect(session.closed).resolves.toBe("Command finished");
      }
    },
  );

  it("retires the expired daemon after a 503 without interrupting its work or unlinking the replacement", async ({
    onTestFinished,
  }) => {
    vi.stubEnv("TMPDIR", await cli.directory());
    const expiry = Math.floor(Date.now() / 1000) + 61;
    let grants = 0;
    server.use(
      http.post(CONNECT_V3_URL, () => {
        grants += 1;
        if (grants === 2) {
          return HttpResponse.json(
            { error: { code: "SERVICE_UNAVAILABLE", message: "Brief outage" } },
            { status: 503 },
          );
        }
        return HttpResponse.json({
          service: "control",
          ticket: `ticket-${grants}`,
          ticketExp: grants === 1 ? expiry : expiry + 300,
          target: {
            nodeId: NODE_ID,
            endpointId: ENDPOINT_ID,
            relayUrls: [],
            directAddrs: ["127.0.0.1:9000"],
          },
        });
      }),
    );
    const log = vi.fn();
    const start = async (session: NodeTunnelSession) => {
      const device = await openCliTunnel({
        service: "control",
        deviceId: DEVICE_ID,
        services: ["svc:resources"],
        dialV3: vi.fn<IrohV3Dial>().mockResolvedValue(session),
        log,
      });
      const handle = await serveRemoteDaemon(DEVICE_ID, device, "control");
      onTestFinished(handle.close);
      return handle.socketPath;
    };
    const session = makeFakeSession(["svc:control"], "standalone", expiry);
    const path = await start(session);
    await vi.waitFor(
      () => {
        expect(log).toHaveBeenCalledWith(
          expect.stringContaining("Brief outage"),
        );
      },
      { timeout: 3000 },
    );
    expect(await pingDaemon(path)).toBe(true);
    const started = deferred<void>();
    const reply = deferred<void>();
    onTestFinished(() => {
      reply.resolve();
    });
    vi.mocked(session.openStream).mockResolvedValue({
      writable: new WritableStream({ close: started.resolve }),
      readable: new ReadableStream({
        async start(controller) {
          await reply.promise;
          controller.enqueue(
            new TextEncoder().encode(
              "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}",
            ),
          );
          controller.close();
        },
      }),
      reset: vi.fn(),
    });
    const snapshot = requestDaemon(
      DEVICE_ID,
      { type: "resources", reason: "Inspect CPU" },
      undefined,
    );
    await started.promise;
    using _clock = vi.spyOn(Date, "now").mockReturnValue(expiry * 1000);
    expect(await pingDaemon(path)).toBe(false);
    const next = await start(makeFakeSession(["svc:control"]));
    expect(next).toBe(path);
    reply.resolve();
    await expect(snapshot).resolves.toEqual({});
    await session.closed;
    expect(await pingDaemon(next)).toBe(true);
    expect(grants).toBe(3);
  });

  it.each([
    [403, "FORBIDDEN", "Access denied"],
    [409, "HOST_UNSUPPORTED", "Host does not support V3"],
    [409, "HOST_OFFLINE", "Host is offline"],
    [
      503,
      "IROH_TRANSPORT_UNAVAILABLE",
      "Host advertises Tunnel v3 without a verified iroh transport",
    ],
    [
      503,
      "IROH_RELAY_UNAVAILABLE",
      "Unable to resolve Okou iroh relays or issue a relay auth token.",
    ],
    [503, "SERVICE_UNAVAILABLE", "Relay unavailable"],
  ])(
    "fails closed when connectV3 returns %s %s",
    async (status, code, message) => {
      server.use(
        http.post(CONNECT_V3_URL, () => {
          return HttpResponse.json({ error: { code, message } }, { status });
        }),
      );

      await expect(
        openCliTunnel({
          deviceId: DEVICE_ID,
          service: "control",
          services: ["svc:exec"],
          dialV3: vi.fn(),
        }),
      ).rejects.toMatchObject({ status, code });
    },
  );

  it("fails closed when native V3 QUIC dial throws", async () => {
    server.use(
      http.post(CONNECT_V3_URL, () => {
        return HttpResponse.json({
          service: "control",
          ticket: "v3-ticket",
          ticketExp: Math.floor(Date.now() / 1000) + 300,
          target: {
            nodeId: NODE_ID,
            endpointId: ENDPOINT_ID,
            relayUrls: ["https://relay.okou.ai"],
            directAddrs: [],
          },
        });
      }),
    );

    const dialV3 = vi
      .fn<IrohV3Dial>()
      .mockRejectedValue(new Error("QUIC handshake failed"));

    await expect(
      openCliTunnel({
        deviceId: DEVICE_ID,
        service: "control",
        services: ["svc:exec"],
        dialV3,
      }),
    ).rejects.toThrow("QUIC handshake failed");

    expect(dialV3).toHaveBeenCalledTimes(1);
  });

  it.each(["runId", "endpointId"] as const)(
    "shares a scheduled Thread renewal with concurrent opens and rejects a changed %s",
    async (changed) => {
      vi.stubEnv("OKOU_TOKEN", makeSandboxToken(SOURCE_RUN_ID));
      const service = "svc:network";
      const calls: unknown[] = [];
      const started = deferred<void>();
      const release = deferred<void>();
      server.use(
        http.post(CONNECT_V3_URL, async ({ request }) => {
          calls.push([
            new URL(request.url).searchParams.get("service"),
            await request.json(),
          ]);
          if (calls.length === 2) {
            started.resolve();
            await release.promise;
          }
          return HttpResponse.json({
            ticket: "ticket-" + calls.length,
            ticketExp: Math.floor(Date.now() / 1000) + 60,
            target: {
              nodeId: NODE_ID,
              runId:
                calls.length > 2 && changed === "runId"
                  ? randomUUID()
                  : TARGET_RUN_ID,
              endpointId:
                calls.length > 2 && changed === "endpointId"
                  ? "b".repeat(64)
                  : ENDPOINT_ID,
              relayUrls: [],
              directAddrs: ["127.0.0.1:41234"],
            },
          });
        }),
      );
      const session = makeFakeSession([service], "sandbox", 0);
      const dial = vi.fn<IrohV3Dial>().mockResolvedValue(session);
      tunnel = await openThreadTunnel(NODE_ID, service, dial);
      expect(calls).toEqual([
        ["sandbox", { threadId: NODE_ID, target: service }],
      ]);
      expect(dial).toHaveBeenCalledWith(
        expect.objectContaining({
          ticket: "ticket-1",
          expectedNodeId: NODE_ID,
        }),
      );
      await started.promise;
      const opens = Promise.all([tunnel.beforeOpen?.(), tunnel.beforeOpen?.()]);
      release.resolve();
      await opens;
      expect(session.reauth).toHaveBeenCalledWith("ticket-2");
      await expect(tunnel.beforeOpen?.()).rejects.toThrow(
        "Thread node changed",
      );
      expect(session.reauth).toHaveBeenCalledTimes(1);
      expect(calls).toEqual(
        Array(3).fill(["sandbox", { threadId: NODE_ID, target: service }]),
      );
    },
  );

  it("rejects a device Welcome even when the Thread network scope matches", async () => {
    vi.stubEnv("OKOU_TOKEN", makeSandboxToken(SOURCE_RUN_ID));
    server.use(
      http.post(CONNECT_V3_URL, () => {
        return HttpResponse.json({
          ticket: "thread",
          ticketExp: Math.floor(Date.now() / 1000) + 60,
          target: {
            nodeId: NODE_ID,
            runId: TARGET_RUN_ID,
            endpointId: ENDPOINT_ID,
            relayUrls: [],
            directAddrs: ["127.0.0.1:41234"],
          },
        });
      }),
    );
    const device = makeFakeSession(["svc:network"], "standalone");
    await expect(
      openThreadTunnel(NODE_ID, "svc:network", async () => {
        return device;
      }),
    ).rejects.toThrow("Unexpected tunnel service");
    await expect(device.closed).resolves.toBe("Service negotiation failed");
  });
});
