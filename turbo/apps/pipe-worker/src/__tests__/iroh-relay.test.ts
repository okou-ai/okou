import { Buffer } from "node:buffer";
import { createHmac, hkdfSync, randomBytes } from "node:crypto";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import { useRelay } from "./relay";

async function deriveContainerAuthToken(
  signingSecretHex: string,
): Promise<string> {
  return Buffer.from(
    hkdfSync(
      "sha256",
      Buffer.from(signingSecretHex, "hex"),
      Buffer.alloc(0),
      "okou-iroh-relay-container-auth-v1",
      32,
    ),
  ).toString("hex");
}

function randomEndpointIdHex(): string {
  return Buffer.from(randomBytes(32)).toString("hex");
}

function signControlRequest(
  signingSecretHex: string,
  pathname: "/v1/iroh/admit" | "/v1/iroh/revoke",
  body: string,
  exp = Math.floor(Date.now() / 1000) + 60,
): { exp: number; sig: string } {
  const sig = createHmac("sha256", Buffer.from(signingSecretHex, "hex"))
    .update(`iroh-admit-v1:${pathname}:${exp}:${body}`)
    .digest("base64url");
  return { exp, sig };
}

async function admitEndpoints(
  origin: URL,
  signingSecretHex: string,
  endpointIds: string[],
  ttlSeconds = 600,
): Promise<Response> {
  const body = JSON.stringify({
    endpointIds,
    exp: Math.floor(Date.now() / 1000) + ttlSeconds,
  });
  const { exp, sig } = signControlRequest(
    signingSecretHex,
    "/v1/iroh/admit",
    body,
  );
  return fetch(`${origin.origin}/v1/iroh/admit?exp=${exp}&sig=${sig}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body,
  });
}

async function revokeEndpoint(
  origin: URL,
  signingSecretHex: string,
  endpointId: string,
): Promise<Response> {
  const body = JSON.stringify({ endpointId });
  const { exp, sig } = signControlRequest(
    signingSecretHex,
    "/v1/iroh/revoke",
    body,
  );
  return fetch(`${origin.origin}/v1/iroh/revoke?exp=${exp}&sig=${sig}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body,
  });
}

async function callAuthorize(
  origin: URL,
  bearerToken: string | null,
  endpointId: string,
): Promise<Response> {
  const headers: Record<string, string> = {
    "X-Iroh-Endpoint-Id": endpointId,
  };
  if (bearerToken !== null) {
    headers.Authorization = `Bearer ${bearerToken}`;
  }
  return fetch(`${origin.origin}/v1/iroh/authorize`, {
    method: "POST",
    headers,
  });
}

describe("pipe-worker production gating (IROH_RELAY_ENABLED unset/false)", () => {
  const relay = useRelay();

  it("returns 404 for all iroh-relay routes when disabled", async (ctx) => {
    const s = relay.session(ctx);
    for (const [method, path] of [
      ["GET", "/ping"],
      ["GET", "/generate_204"],
      ["GET", "/relay"],
      ["POST", "/v1/iroh/admit"],
      ["POST", "/v1/iroh/revoke"],
      ["POST", "/v1/iroh/authorize"],
    ] as const) {
      const res = await fetch(`${s.origin.origin}${path}`, { method });
      expect(res.status, `${method} ${path}`).toBe(404);
    }
  });
});

describe("pipe-worker Worker + Container iroh-relay admission, proxy & revocation", () => {
  const relay = useRelay({
    irohRelay: {
      enabled: true,
      maxConnPerIp: 4,
    },
  });

  it("serves /ping and /generate_204 at the edge and rejects non-WebSocket /relay with 426", async (ctx) => {
    const s = relay.session(ctx);

    const ping = await fetch(`${s.origin.origin}/ping`);
    expect(ping.status).toBe(200);
    expect(await ping.text()).toBe("ok");

    const probe = await fetch(`${s.origin.origin}/generate_204`, {
      headers: { "X-Iroh-Challenge": "probe_123" },
    });
    expect(probe.status).toBe(204);
    expect(probe.headers.get("X-Iroh-Response")).toBe("response probe_123");

    const badProbe = await fetch(`${s.origin.origin}/generate_204`, {
      headers: { "X-Iroh-Challenge": "bad challenge!" },
    });
    expect(badProbe.status).toBe(400);

    const nonWs = await fetch(`${s.origin.origin}/relay`);
    expect(nonWs.status).toBe(426);
  });

  it("fails closed on /relay when zero endpoints are admitted and validates signed /v1/iroh/admit", async (ctx) => {
    const s = relay.session(ctx);

    // Unauthenticated /v1/iroh/admit is rejected with 401.
    const unauth = await fetch(`${s.origin.origin}/v1/iroh/admit`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        endpointIds: [randomEndpointIdHex()],
        exp: Math.floor(Date.now() / 1000) + 600,
      }),
    });
    expect(unauth.status).toBe(401);

    // Zero admitted endpoints -> /relay fails closed with 403 before touching Container.
    const deniedUpgrade = await s.runtime.dispatchFetch(
      `${s.origin.origin}/relay`,
      {
        headers: {
          Upgrade: "websocket",
          "Sec-WebSocket-Protocol": "iroh-relay-v3",
          "CF-Connecting-IP": "198.51.100.1",
        },
      },
    );
    expect(deniedUpgrade.status).toBe(403);
  });

  it("admits at connection time via [access.http], rejects revoked reconnects, and leaves other users' active sockets intact without restarting Container", async (ctx) => {
    const s = relay.session(ctx);
    const hostAEid = randomEndpointIdHex();
    const hostBEid = randomEndpointIdHex();
    const rogueEid = randomEndpointIdHex();
    const authToken = await deriveContainerAuthToken(s.signingSecret);

    // Admit two independent Okou endpoints (hostA and hostB).
    const admitRes = await admitEndpoints(s.origin, s.signingSecret, [
      hostAEid,
      hostBEid,
    ]);
    expect(admitRes.status).toBe(204);

    // Missing or wrong bearer token -> 401.
    expect((await callAuthorize(s.origin, null, hostAEid)).status).toBe(401);
    expect(
      (await callAuthorize(s.origin, "0".repeat(64), hostAEid)).status,
    ).toBe(401);

    // Admitted endpoints -> 200 "true".
    const okResA = await callAuthorize(s.origin, authToken, hostAEid);
    expect(okResA.status).toBe(200);
    expect(await okResA.text()).toBe("true");
    const okResB = await callAuthorize(s.origin, authToken, hostBEid);
    expect(okResB.status).toBe(200);
    expect(await okResB.text()).toBe("true");

    // Non-admitted rogue endpoint -> 403 "false" (no open relay even while admitted endpoints exist).
    const rogueRes = await callAuthorize(s.origin, authToken, rogueEid);
    expect(rogueRes.status).toBe(403);
    expect(await rogueRes.text()).toBe("false");

    // WebSocket upgrade to /relay succeeds via Container and preserves Sec-WebSocket-Protocol.
    const wsRes = await s.runtime.dispatchFetch(`${s.origin.origin}/relay`, {
      headers: {
        Upgrade: "websocket",
        "Sec-WebSocket-Protocol": "iroh-relay-v3",
        "CF-Connecting-IP": "198.51.100.10",
      },
    });
    expect(wsRes.status).toBe(101);
    expect(wsRes.headers.get("Sec-WebSocket-Protocol")).toBe("iroh-relay-v3");
    expect(wsRes.webSocket).toBeTruthy();

    const ws = wsRes.webSocket!;
    ws.accept();
    let wsClosed = false;
    ws.addEventListener("close", () => {
      wsClosed = true;
    });
    try {
      const waitEcho = (payload: string) => {
        return new Promise<string>((resolve) => {
          ws.addEventListener(
            "message",
            (ev) => {
              resolve(String(ev.data));
            },
            { once: true },
          );
          ws.send(payload);
        });
      };
      expect(await waitEcho("ping-frame")).toBe("ping-frame");

      // Revoking hostA (e.g. normal host shutdown or admin revoke) removes hostA
      // from future [access.http] admission WITHOUT destroying/restarting the
      // Container or disconnecting hostB's active relay socket.
      const revokeARes = await revokeEndpoint(
        s.origin,
        s.signingSecret,
        hostAEid,
      );
      expect(revokeARes.status).toBe(204);

      // Negative check: revoked hostA is rejected if it attempts to reconnect.
      const afterRevokeA = await callAuthorize(s.origin, authToken, hostAEid);
      expect(afterRevokeA.status).toBe(403);
      expect(await afterRevokeA.text()).toBe("false");

      // Other user (hostB) stays authorized and its existing socket stays open.
      const stillOkB = await callAuthorize(s.origin, authToken, hostBEid);
      expect(stillOkB.status).toBe(200);
      expect(await stillOkB.text()).toBe("true");
      expect(wsClosed).toBe(false);
      expect(await waitEcho("still-alive-after-revoke")).toBe(
        "still-alive-after-revoke",
      );

      // Verify the mock Container received zero destroy/reset calls.
      const containerNs = await s.runtime.getDurableObjectNamespace(
        "IROH_RELAY_CONTAINER",
      );
      const containerStub = containerNs.get(containerNs.idFromName("primary"));
      const mockStateRes = await containerStub.fetch(
        "https://internal/internal/mock-state",
      );
      const mockState = (await mockStateRes.json()) as {
        destroyCalls: number;
        unexpectedControlCalls: number;
        activeSockets: number;
      };
      expect(mockState.destroyCalls).toBe(0);
      expect(mockState.unexpectedControlCalls).toBe(0);
      expect(mockState.activeSockets).toBe(1);

      // Revoking the final endpoint also does not restart the Container, while
      // future /relay upgrades fail closed with 403.
      expect(
        (await revokeEndpoint(s.origin, s.signingSecret, hostBEid)).status,
      ).toBe(204);
      expect(wsClosed).toBe(false);
      expect((await callAuthorize(s.origin, authToken, hostBEid)).status).toBe(
        403,
      );
      const blockedReconnect = await s.runtime.dispatchFetch(
        `${s.origin.origin}/relay`,
        {
          headers: {
            Upgrade: "websocket",
            "Sec-WebSocket-Protocol": "iroh-relay-v3",
            "CF-Connecting-IP": "198.51.100.11",
          },
        },
      );
      expect(blockedReconnect.status).toBe(403);
    } finally {
      ws.close();
    }
  });

  it("enforces per-IP connection rate limits at the edge before waking the Container", async (ctx) => {
    const s = relay.session(ctx);
    const eid = randomEndpointIdHex();
    expect(
      (await admitEndpoints(s.origin, s.signingSecret, [eid])).status,
    ).toBe(204);

    const ip = "203.0.113.77";
    const sockets: { close(): void }[] = [];
    try {
      for (let i = 0; i < 4; i += 1) {
        const res = await s.runtime.dispatchFetch(`${s.origin.origin}/relay`, {
          headers: {
            Upgrade: "websocket",
            "Sec-WebSocket-Protocol": "iroh-relay-v3",
            "CF-Connecting-IP": ip,
          },
        });
        expect(res.status, `conn ${i + 1}`).toBe(101);
        res.webSocket?.accept();
        if (res.webSocket) sockets.push(res.webSocket);
      }

      // 5th connection within the 1-minute window is rate-limited with 429.
      const limited = await s.runtime.dispatchFetch(
        `${s.origin.origin}/relay`,
        {
          headers: {
            Upgrade: "websocket",
            "Sec-WebSocket-Protocol": "iroh-relay-v3",
            "CF-Connecting-IP": ip,
          },
        },
      );
      expect(limited.status).toBe(429);
    } finally {
      for (const ws of sockets) {
        ws.close();
      }
    }
  });

  it("registers IrohRelayContainer.outboundByHost via assignment so ES2022 class fields do not shadow Container's setter", () => {
    const bundlePath = fileURLToPath(
      new URL("../../dist/index.js", import.meta.url).href,
    );
    const bundle = readFileSync(bundlePath, "utf8");
    expect(bundle).not.toMatch(/\bstatic\s+outboundByHost\s*=/u);
    expect(bundle).toMatch(/\bIrohRelayContainer\.outboundByHost\s*=/u);
  });
});
