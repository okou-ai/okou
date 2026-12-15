import { describe, expect, it } from "vitest";
import { CHANNEL_ID, MESSAGE_ID, useRelay } from "./relay-fixture";

describe("Discord Gateway session start limits", () => {
  const sharedRelay = useRelay();

  it("starts with a zero reset delay and relays mentions and DMs", async (context) => {
    const relay = sharedRelay.session(context);
    relay.gatewayMetadata.session_start_limit.reset_after = 0;

    const gateway = await relay.start();
    gateway.hello();
    await gateway.next(2);
    gateway.ready();
    gateway.message();
    const directMessageId = "100000000000000020";
    gateway.send({
      op: 0,
      t: "MESSAGE_CREATE",
      s: 3,
      d: {
        id: directMessageId,
        channel_id: CHANNEL_ID,
        author: { id: "100000000000000005", username: "member", bot: false },
        content: "Hello",
        mentions: [],
        attachments: [],
        type: 0,
      },
    });

    for (const id of [MESSAGE_ID, directMessageId]) {
      const delivery = await relay.deliveries.next();
      expect(JSON.parse(delivery.rawBody)).toMatchObject({
        eventType: "MESSAGE_CREATE",
        eventId: `MESSAGE_CREATE:${id}`,
        payload: { id },
      });
    }
    await relay.waitForHealth({
      connected: true,
      resumable: true,
      pending: 0,
      connection: { stage: "ready", failures: 0, lastFailure: null },
    });
  });

  it("waits for available sessions even when the reset delay is zero", async (context) => {
    const relay = sharedRelay.session(context);
    relay.gatewayMetadata.session_start_limit.remaining = 0;
    relay.gatewayMetadata.session_start_limit.reset_after = 0;
    expect((await relay.request("/start")).status).toBe(200);
    await relay.discoveries.next();
    await relay.waitForHealth({
      connected: false,
      connection: { stage: "session-limit-wait", lastFailure: null },
    });

    relay.gatewayMetadata.session_start_limit.remaining = 1;
    const gateway = await relay.connections.next();
    gateway.hello();
    await gateway.next(2);
    gateway.ready();
    await relay.waitForHealth({
      connected: true,
      connection: { stage: "ready" },
    });
  });
});
