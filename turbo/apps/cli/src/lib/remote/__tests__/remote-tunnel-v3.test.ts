import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type {
  NodeTunnelSession,
  NodeTunnelWelcome,
} from "@okouai/core/node-tunnel/session";
import type { IrohV3Dial } from "@okouai/core/node-tunnel/guest-relay";
import { server } from "../../../mocks/server";
import { openCliTunnel, openSandboxTunnel, type CliTunnel } from "../tunnel";

const BASE_URL = "http://localhost:3000";
const CONNECT_V3_URL = `${BASE_URL}/api/node-tunnel/v3/connect`;
const TICKETS_URL = `${BASE_URL}/api/node-tunnel/tickets`;
const PIPES_URL = `${BASE_URL}/api/node-tunnel/pipes`;
const SANDBOX_OPEN_URL = `${BASE_URL}/api/node-tunnel/sandbox/port`;
const CONNECTION_ID = "11111111-1111-4111-8111-111111111111";
const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const ENDPOINT_ID = "a".repeat(64);
const SOURCE_RUN_ID = "22222222-2222-4222-8222-222222222222";
const TARGET_RUN_ID = "33333333-3333-4333-8333-333333333333";

function makeFakeSession(
  services: string[],
  kind: NodeTunnelWelcome["kind"] = "standalone",
): NodeTunnelSession {
  let resolveClosed!: (reason: string) => void;
  const closed = new Promise<string>((resolve) => {
    resolveClosed = resolve;
  });
  return {
    welcome: {
      version: 2,
      nodeId: NODE_ID,
      kind,
      nodeVersion: "1.27.0",
      services,
      limits: { maxStreams: 128 },
      sessionId: "v3-session-1",
      ticketExp: Math.floor(Date.now() / 1000) + 300,
      endpointId: ENDPOINT_ID,
      transportPath: "direct",
    },
    closed,
    openStream: vi.fn(),
    ping: vi.fn().mockResolvedValue(5),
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

describe("CLI Tunnel v3 native QUIC and zero V3->V2 fallback", () => {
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

  it("dials native Tunnel v3 directly and never touches V2 tickets or pipes", async () => {
    const v2Calls: string[] = [];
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
      http.post(TICKETS_URL, () => {
        v2Calls.push("tickets");
        return HttpResponse.json({}, { status: 500 });
      }),
      http.post(PIPES_URL, () => {
        v2Calls.push("pipes");
        return HttpResponse.json({}, { status: 500 });
      }),
    );

    const dialV3 = vi
      .fn<IrohV3Dial>()
      .mockResolvedValue(makeFakeSession(["svc:control"]));

    tunnel = await openCliTunnel({
      service: "control",
      connectionId: CONNECTION_ID,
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
    expect(tunnel.ticket()).toBe("v3-eid-bound-ticket");
    expect(v2Calls).toStrictEqual([]);
  });

  it("keeps the current ticket and stops renewing when reauthorization is denied", async () => {
    const session = makeFakeSession(["svc:control"]);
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
      connectionId: CONNECTION_ID,
      services: ["svc:exec"],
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
    expect(tunnel.ticket()).toBe("ticket-1");
  });

  it.each([
    [403, "FORBIDDEN", "Access denied"],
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
    "fails closed without V2 fallback when connectV3 returns %s %s",
    async (status, code, message) => {
      const v2Calls: string[] = [];
      server.use(
        http.post(CONNECT_V3_URL, () => {
          return HttpResponse.json({ error: { code, message } }, { status });
        }),
        http.post(TICKETS_URL, () => {
          v2Calls.push("tickets");
          return HttpResponse.json({}, { status: 500 });
        }),
        http.post(PIPES_URL, () => {
          v2Calls.push("pipes");
          return HttpResponse.json({}, { status: 500 });
        }),
      );

      await expect(
        openCliTunnel({
          connectionId: CONNECTION_ID,
          services: ["svc:exec"],
          dialV3: vi.fn(),
        }),
      ).rejects.toMatchObject({ status, code });

      expect(v2Calls).toStrictEqual([]);
    },
  );

  it("fails closed without V2 fallback when native V3 QUIC dial throws", async () => {
    const v2Calls: string[] = [];
    server.use(
      http.post(CONNECT_V3_URL, () => {
        return HttpResponse.json({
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
      http.post(TICKETS_URL, () => {
        v2Calls.push("tickets");
        return HttpResponse.json({}, { status: 500 });
      }),
      http.post(PIPES_URL, () => {
        v2Calls.push("pipes");
        return HttpResponse.json({}, { status: 500 });
      }),
    );

    const dialV3 = vi
      .fn<IrohV3Dial>()
      .mockRejectedValue(new Error("QUIC handshake failed"));

    await expect(
      openCliTunnel({
        connectionId: CONNECTION_ID,
        services: ["svc:exec"],
        dialV3,
      }),
    ).rejects.toThrow("QUIC handshake failed");

    expect(dialV3).toHaveBeenCalledTimes(1);
    expect(v2Calls).toStrictEqual([]);
  });

  it("uses native Tunnel v3 for Sandbox targets when v3 is advertised and never falls back to V2", async () => {
    vi.stubEnv("OKOU_TOKEN", makeSandboxToken(SOURCE_RUN_ID));
    const ticketExp = Math.floor(Date.now() / 1000) + 300;
    server.use(
      http.post(SANDBOX_OPEN_URL, () => {
        return HttpResponse.json({
          authorization: {
            ticket: "sandbox-v3-ticket",
            ticketExp,
            nodeId: NODE_ID,
            localPort: null,
          },
          grant: {
            mode: "tunnel",
            pipeId: "A".repeat(43),
            sub: "org_test:user_test",
            port: 1,
            exp: ticketExp,
            clientSig: "C".repeat(43),
            relayUrl: "wss://relay.okou.ai",
          },
          v3: {
            target: {
              nodeId: NODE_ID,
              endpointId: ENDPOINT_ID,
              relayUrls: ["https://wnam.relay.okou.site"],
              relayToken: "okr1.sandbox-payload.sig",
              directAddrs: ["127.0.0.1:41234"],
            },
          },
        });
      }),
    );

    const dialV3 = vi
      .fn<IrohV3Dial>()
      .mockResolvedValue(makeFakeSession([`tcp://127.0.0.1:8080`], "sandbox"));

    tunnel = await openSandboxTunnel(TARGET_RUN_ID, 8080, { dialV3 });
    expect(dialV3).toHaveBeenCalledTimes(1);
    expect(dialV3).toHaveBeenCalledWith(
      expect.objectContaining({
        target: {
          nodeId: NODE_ID,
          endpointId: ENDPOINT_ID,
          relayUrls: ["https://wnam.relay.okou.site"],
          relayToken: "okr1.sandbox-payload.sig",
          directAddrs: ["127.0.0.1:41234"],
        },
      }),
    );
    expect(tunnel.ticket()).toBe("sandbox-v3-ticket");

    // If V3 dial fails, openSandboxTunnel must throw rather than falling back to V2 dialGuestRelay.
    const failingDialV3 = vi
      .fn<IrohV3Dial>()
      .mockRejectedValue(new Error(`v3 sandbox dial failed ${randomUUID()}`));
    await expect(
      openSandboxTunnel(TARGET_RUN_ID, 8080, { dialV3: failingDialV3 }),
    ).rejects.toThrow("v3 sandbox dial failed");
  });
});
