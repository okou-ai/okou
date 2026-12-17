import { Response } from "miniflare";
import { describe, expect, it } from "vitest";
import { createRestartableRelay, useRelay } from "./relay-fixture";

describe("Discord Gateway connection health", () => {
  describe("live runtime", () => {
    const sharedRelay = useRelay();

    it.for([
      { endpoint: "gatewayReply", stage: "gateway-discovery" },
      { endpoint: "applicationReply", stage: "application-discovery" },
      { endpoint: "handshakeReply", stage: "websocket-handshake" },
    ] as const)(
      "reports $stage failures separately from delivery and recovers",
      { timeout: 15_000 },
      async ({ endpoint, stage }, context) => {
        const relay = sharedRelay.session(context);
        relay[endpoint] = () => {
          // Let the retry proceed independently of when the test reads health.
          relay[endpoint] = null;
          return new Response("private provider error", { status: 503 });
        };
        const gateway = await relay.start();
        gateway.hello();
        await gateway.next(2);
        gateway.ready();
        await relay.waitForHealth({
          running: true,
          connected: true,
          resumable: true,
          deliveryFailures: 0,
          connection: {
            stage: "ready",
            httpStatus: null,
            failures: 0,
            reconnectAt: null,
            lastFailure: {
              stage,
              reason: "connection-error",
              httpStatus: 503,
              exceptionType: "Error",
              retryCount: 1,
              retryDelayMs: expect.any(Number),
            },
          },
        });
      },
    );

    it.for([
      { status: 401, reason: "authentication", running: false },
      { status: 403, reason: "authentication", running: false },
      { status: 429, reason: "rate-limit", running: true },
    ])(
      "distinguishes discovery HTTP $status",
      async ({ status, reason, running }, context) => {
        const relay = sharedRelay.session(context);
        relay.gatewayReply = () => {
          return new Response(null, {
            status,
            headers: { "Retry-After": "30" },
          });
        };
        expect((await relay.request("/start")).status).toBe(200);
        // Health is ordered after the alarm that made this discovery request.
        await relay.discoveries.next();
        expect(await relay.health()).toMatchObject({
          running,
          connected: false,
          deliveryFailures: 0,
          fatal: running ? null : "gateway-authentication",
          connection: {
            stage: running ? "backoff" : "stopped",
            failures: running ? 1 : 0,
            reconnectAt: running ? expect.any(Number) : null,
            lastFailure: {
              stage: "gateway-discovery",
              reason,
              httpStatus: status,
              exceptionType: null,
              retryDelayMs: running ? 30_000 : null,
            },
          },
        });
      },
    );

    it.for([
      { body: "private invalid JSON", exceptionType: "SyntaxError" },
      {
        body: '{"url":"private malformed metadata"}',
        exceptionType: "ValidationError",
      },
    ])(
      "classifies $exceptionType without the response body",
      async ({ body, exceptionType }, context) => {
        const relay = sharedRelay.session(context);
        relay.gatewayReply = () => {
          return new Response(body, {
            headers: { "Content-Type": "application/json" },
          });
        };
        expect((await relay.request("/start")).status).toBe(200);
        await relay.discoveries.next();
        await relay.waitForHealth({
          connection: {
            lastFailure: {
              stage: "gateway-discovery",
              httpStatus: 200,
              exceptionType,
            },
          },
        });
        expect(JSON.stringify(await relay.health())).not.toContain("private");
      },
    );

    it("distinguishes an open socket, Hello, READY and RESUMED", async (context) => {
      const relay = sharedRelay.session(context);
      const gateway = await relay.start();
      expect(await relay.health()).toMatchObject({
        connected: true,
        resumable: false,
        connection: { stage: "awaiting-hello" },
      });
      gateway.hello();
      await gateway.next(2);
      expect(await relay.health()).toMatchObject({
        resumable: false,
        connection: { stage: "awaiting-ready" },
      });
      gateway.ready();
      await relay.waitForHealth({ connection: { stage: "ready" } });

      gateway.send({ op: 7, d: null });
      await gateway.closed.promise;
      const resumed = await relay.connections.next();
      resumed.hello();
      await resumed.next(6);
      expect(await relay.health()).toMatchObject({
        resumable: true,
        connection: {
          stage: "awaiting-resumed",
          failures: 1,
          lastFailure: { stage: "ready", reason: "server-reconnect" },
        },
      });
      resumed.send({ op: 0, t: "RESUMED", s: 2, d: {} });
      await relay.waitForHealth({
        connection: { stage: "ready", failures: 0 },
      });

      resumed.socket.close(4014, "private close reason");
      await relay.waitForHealth({
        running: false,
        fatal: "gateway-close-4014",
        connection: {
          stage: "stopped",
          lastFailure: {
            stage: "ready",
            reason: "socket-close",
            closeCode: 4014,
          },
        },
      });
      expect(JSON.stringify(await relay.health())).not.toContain("private");
    });

    it("reports an exhausted Identify budget without inventing a connection failure", async (context) => {
      const relay = sharedRelay.session(context);
      relay.gatewayMetadata.session_start_limit.remaining = 0;
      expect((await relay.request("/start")).status).toBe(200);
      await relay.discoveries.next();
      await relay.waitForHealth({
        running: true,
        connected: false,
        connection: {
          stage: "session-limit-wait",
          failures: 0,
          reconnectAt: expect.any(Number),
          lastFailure: null,
        },
      });
    });
  });

  describe("across restarts", () => {
    it("retains the durable retry count but discards runtime details on restart", async (context) => {
      const relay = await createRestartableRelay(context);
      relay.gatewayReply = () => {
        return new Response(null, {
          status: 429,
          headers: { "Retry-After": "30" },
        });
      };
      expect((await relay.request("/start")).status).toBe(200);
      await relay.discoveries.next();
      await relay.waitForHealth({
        connection: { failures: 1, lastFailure: { reason: "rate-limit" } },
      });
      expect((await relay.request("/stop")).status).toBe(200);
      await relay.restart();
      expect(await relay.health()).toMatchObject({
        running: false,
        connection: { stage: "stopped", failures: 1, lastFailure: null },
      });
    });
  });
});
