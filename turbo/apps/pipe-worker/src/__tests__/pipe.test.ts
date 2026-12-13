import { describe, expect, it } from "vitest";
import { grant, pipeId, useRelay } from "./relay";

const relay = useRelay();

describe("tunnel relay", () => {
  it("reports the host edge only on its own upgrade", async (context) => {
    const { upgradeHeaders } = relay.session(context);
    const host = await upgradeHeaders("host");
    const client = await upgradeHeaders("client");
    expect(host.get("x-okou-country")).toBe("JP");
    expect(host.get("x-okou-colo")).toBe("NRT");
    expect(client.has("x-okou-country")).toBe(false);
    expect(client.has("x-okou-colo")).toBe(false);
  });
  it("pairs both peers before forwarding binary frames in order and unchanged", async (context) => {
    const { pair } = relay.session(context);
    const { client, host } = await pair();
    const first = new Uint8Array([0, 255, 1]);
    const second = new Uint8Array([2, 3]);
    const reply = new Uint8Array([4, 5]);
    client.socket.send(first);
    client.socket.send(second);
    host.socket.send(reply);
    expect(await host.next()).toEqual(first.buffer);
    expect(await host.next()).toEqual(second.buffer);
    expect(await client.next()).toEqual(reply.buffer);
  });

  it("keeps simultaneous tunnels for the same user separate", async (context) => {
    const { pair } = relay.session(context);
    const first = await pair();
    const second = await pair(pipeId());
    const a = new Uint8Array([1]);
    const b = new Uint8Array([2]);
    first.client.socket.send(a);
    second.client.socket.send(b);
    expect(await first.host.next()).toEqual(a.buffer);
    expect(await second.host.next()).toEqual(b.buffer);
  });

  it("answers pings while waiting for the other peer", async (context) => {
    const { connect, ticket } = relay.session(context);
    const client = await connect(ticket.url("client"));
    client.socket.send("ping");
    expect(await client.next()).toBe("pong");
  });

  it("rejects a second client without displacing the waiting client", async (context) => {
    const { connect, ticket, request } = relay.session(context);
    const client = await connect(ticket.url("client"));
    expect((await request(ticket.url("client"))).status).toBe(409);
    const host = await connect(ticket.url("host"));
    expect(await host.control()).toEqual({ type: "paired" });
    expect(await client.control()).toEqual({ type: "paired" });
    host.socket.send(new Uint8Array([42]));
    expect(await client.next()).toEqual(new Uint8Array([42]).buffer);
  });

  it("keeps an established tunnel usable when a second host attempts to join", async (context) => {
    const { pair, ticket, request } = relay.session(context);
    const { client, host } = await pair();
    expect((await request(ticket.url("host"))).status).toBe(409);
    client.socket.send(new Uint8Array([7]));
    expect(await host.next()).toEqual(new Uint8Array([7]).buffer);
  });

  it("delivers the full close notice to both peers before a UTF-8 safe close frame", async (context) => {
    const { pair } = relay.session(context);
    const { client, host } = await pair();
    // Exercise the close handshake on an active tunnel. An idle peer may
    // receive the notice well before the transport finishes closing.
    const payload = new Uint8Array([42]);
    host.socket.send(payload);
    expect(await client.next()).toEqual(payload.buffer);
    const prefix = "a".repeat(121);
    const reason = prefix + "关闭";
    client.socket.send(JSON.stringify({ type: "close", reason }));
    for (const peer of [client, host]) {
      expect(await peer.control()).toEqual({ type: "closed", reason });
      expect(await peer.closed).toEqual({ code: 1000, reason: prefix });
    }
  });

  it.for(["host", "client"] as const)(
    "notifies the idle peer when the %s drops",
    async (role, context) => {
      const { pair } = relay.session(context);
      const peers = await pair();
      peers[role].socket.close(1000, "lost");
      const survivor = peers[role === "host" ? "client" : "host"];
      const reason = "Tunnel peer disconnected";
      expect(await survivor.control()).toEqual({ type: "closed", reason });
    },
  );
});

describe("signed grant expiry", () => {
  // The grant expires after the pairing window but before the one-hour cap.
  const ticket = grant(600);
  const expiring = useRelay({
    secret: ticket.secret,
    advanceTo: ticket.expires * 1000,
  });

  it("notifies both peers when the signed grant expires", async (context) => {
    const { pair } = expiring.session(context, { ticket });
    const { client, host } = await pair();
    const notice = { type: "closed", reason: "Pipe expired" };
    expect(await client.control()).toEqual(notice);
    expect(await host.control()).toEqual(notice);
  });
});

describe("managed access", () => {
  it("consumes both role grants when a managed tunnel closes normally", async (context) => {
    const { ticket, pair, request } = relay.session(context, { managed: true });
    const { client, host } = await pair();
    client.socket.send(JSON.stringify({ type: "close", reason: "Done" }));
    await host.control();
    expect((await request(ticket.url("client"))).status).toBe(403);
    expect((await request(ticket.url("host"))).status).toBe(403);
  });
  it("disconnects both ends without disturbing another service and refuses replay", async (context) => {
    const { ticket, pair, request, revoke } = relay.session(context, {
      managed: true,
    });
    const denied = await pair();
    const retained = await pair(pipeId());
    expect(await revoke(ticket.id, grant().secret)).toBe(401);
    denied.client.socket.send(new Uint8Array([1]));
    expect(await denied.host.next()).toEqual(new Uint8Array([1]).buffer);
    expect(await revoke()).toBe(204);
    for (const peer of [denied.client, denied.host]) {
      expect(await peer.control()).toEqual({
        type: "closed",
        reason: "Access revoked",
      });
    }
    expect(await revoke()).toBe(204);
    expect((await request(ticket.url("client"))).status).toBe(403);
    retained.host.socket.send(new Uint8Array([2]));
    expect(await retained.client.next()).toEqual(new Uint8Array([2]).buffer);
  });
  it("refuses late and unpaired sockets when permission is removed", async (context) => {
    const { ticket, connect, request, revoke } = relay.session(context);
    const host = await connect(ticket.url("host"));
    expect(await revoke()).toBe(204);
    expect(await host.control()).toEqual({
      type: "closed",
      reason: "Access revoked",
    });
    expect((await request(ticket.url("client"))).status).toBe(403);
    const id = pipeId();
    expect(await revoke(id)).toBe(204);
    expect((await request(ticket.url("host", { id }))).status).toBe(403);
  });
});
