import { Response } from "miniflare";
import { describe, expect, it } from "vitest";
import { APPLICATION_ID, useRelay } from "./relay-fixture";

// Exercise the deployed Worker and external Discord HTTP/WebSocket boundaries.
describe("Discord application message-content capability", () => {
  const sharedRelay = useRelay();

  it.for([
    { flags: 0, expected: 4609 },
    { flags: 1 << 18, expected: 4609 + 32768 },
  ])(
    "identifies with intents $expected for verified metadata flags=$flags",
    async ({ expected, flags }, context) => {
      const relay = sharedRelay.session(context);
      relay.applicationMetadata = { id: APPLICATION_ID, flags };
      const gateway = await relay.start();
      gateway.hello();
      expect((await gateway.next(2)).d).toMatchObject({ intents: expected });
    },
  );

  it("rejects a bot credential for a different application before opening a socket", async (context) => {
    const relay = sharedRelay.session(context);
    relay.applicationMetadata = { id: "100000000000000099", flags: 1 << 18 };
    expect((await relay.request("/start")).status).toBe(200);
    await relay.applications.next();
    await relay.waitForHealth({
      running: false,
      fatal: "application-mismatch",
    });
    expect(relay.opened).toEqual([]);
  });

  it.for([401, 403])(
    "halts without identifying when capability discovery returns %i",
    async (status, context) => {
      const relay = sharedRelay.session(context);
      relay.applicationReply = () => {
        return new Response(null, { status });
      };
      expect((await relay.request("/start")).status).toBe(200);
      await relay.applications.next();
      await relay.waitForHealth({
        running: false,
        fatal: "gateway-authentication",
      });
      expect(relay.opened).toEqual([]);
    },
  );

  it.for([{ id: APPLICATION_ID }, "unavailable"] as const)(
    "does not identify from failed or malformed discovery, and recovers on a verified read",
    async (application, context) => {
      const relay = sharedRelay.session(context);
      relay.applicationReply = () => {
        return application === "unavailable"
          ? new Response(null, { status: 500 })
          : Response.json(application);
      };
      expect((await relay.request("/start")).status).toBe(200);
      await relay.applications.next();
      expect(relay.opened).toEqual([]);
      relay.applicationReply = null;
      const gateway = await relay.connections.next();
      gateway.hello();
      expect((await gateway.next(2)).d).toMatchObject({ intents: 4609 });
    },
  );

  it("honors capability-discovery Retry-After before identifying", async (context) => {
    const relay = sharedRelay.session(context);
    relay.applicationReply = () => {
      relay.applicationReply = null;
      return new Response(null, {
        status: 429,
        headers: { "Retry-After": "1" },
      });
    };
    expect((await relay.request("/start")).status).toBe(200);
    await relay.applications.next();
    const limitedAt = Date.now();
    await relay.applications.next();
    expect(Date.now() - limitedAt).toBeGreaterThanOrEqual(900);
    const gateway = await relay.connections.next();
    gateway.hello();
    expect((await gateway.next(2)).d).toMatchObject({ intents: 4609 });
  });

  it("refreshes the capability before a new Identify after session invalidation", async (context) => {
    const relay = sharedRelay.session(context);
    relay.applicationMetadata.flags = 1 << 19;
    const gateway = await relay.start();
    gateway.hello();
    expect((await gateway.next(2)).d).toMatchObject({ intents: 4609 + 32768 });
    gateway.ready("authorized-session");
    await relay.waitForHealth({ resumable: true });
    relay.applicationMetadata.flags = 0;
    gateway.socket.close(4007, "Invalid sequence");
    const replacement = await relay.connections.next();
    replacement.hello();
    expect((await replacement.next(2)).d).toMatchObject({ intents: 4609 });
  }, 10_000);
});
