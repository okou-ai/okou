import { createHmac, randomUUID } from "node:crypto";
import { describe, it, expect } from "vitest";
import { pipeId, useRelay } from "./relay";

const relay = useRelay();
describe("per-node rendezvous", () => {
  it("delivers private events, consumes a warm offer once and fences a replaced generation", async (context) => {
    const { ticket, runtime, connect, request } = relay.session(context);
    const host = randomUUID();
    function url(action: string, generation = 1, body = "") {
      const target = new URL(
        `https://pipe.example/v1/nodes/${host}/${generation}/${action}`,
      );
      const exp = Math.floor(Date.now() / 1000) + 30;
      const sig = createHmac("sha256", Buffer.from(ticket.secret, "hex"))
        .update(`node-v1:${target.pathname}:${exp}:${body}`)
        .digest("base64url");
      target.search = new URLSearchParams({ exp: String(exp), sig }).toString();
      return target;
    }
    const presence = () => {
      return request(url("presence"), false);
    };
    expect((await presence()).status).toBe(409);
    const node = await connect(url("host"));
    expect((await presence()).status).toBe(204);
    const slot = randomUUID();
    node.socket.send(JSON.stringify({ slot, offer: "warm" }));
    expect(await node.control()).toEqual({ type: "stored", slot });
    const event = url("event", 1, "encrypted");
    expect(
      (
        await runtime.dispatchFetch(event.href, {
          method: "POST",
          body: "modified",
        })
      ).status,
    ).toBe(403);
    expect(
      (
        await runtime.dispatchFetch(event.href, {
          method: "POST",
          body: "encrypted",
        })
      ).status,
    ).toBe(204);
    expect(await node.next()).toBe("encrypted");
    const client = await connect(url(ticket.id));
    expect(await node.control()).toEqual({
      type: "start",
      pipeId: ticket.id,
      slot,
    });
    expect(await client.next()).toBe("warm");
    client.socket.send("answer");
    expect(await node.control()).toEqual({
      type: "signal",
      pipeId: ticket.id,
      frame: "answer",
    });
    const other = pipeId();
    const second = await connect(url(other));
    expect(await node.control()).toEqual({ type: "start", pipeId: other });
    node.socket.send(JSON.stringify({ pipeId: other, offer: "cold" }));
    expect(await second.next()).toBe("cold");
    second.socket.close();
    await second.closed;
    expect((await request(url(other))).status).toBe(409);
    await connect(url("host", 2));
    await client.closed;
    await node.closed;
    expect((await presence()).status).toBe(409);
    expect((await request(url("host"))).status).toBe(409);
    expect(
      (
        await runtime.dispatchFetch(event.href, {
          method: "POST",
          body: "encrypted",
        })
      ).status,
    ).toBe(409);
  });
});
