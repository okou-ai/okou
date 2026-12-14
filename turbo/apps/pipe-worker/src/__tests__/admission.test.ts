import { describe, expect, it } from "vitest";
import { grant, pipeId, useRelay } from "./relay";

const relay = useRelay();

describe("relay readiness", () => {
  const health = new URL("https://pipe.example/healthz");
  it("reports a ready signer", async (context) => {
    const { request } = relay.session(context);
    expect(await request(health, false)).toEqual({ status: 200, body: "ok" });
  });
  describe.for([
    { name: "missing", secret: null },
    { name: "malformed", secret: "not-a-key" },
  ])("with a $name signing key", ({ secret }) => {
    const misconfigured = useRelay({ secret });
    it("fails closed", async (context) => {
      const { ticket, request } = misconfigured.session(context);
      expect((await request(health, false)).status).toBe(503);
      expect((await request(ticket.url("client"))).status).toBe(401);
    });
  });
});

describe("WebSocket upgrade", () => {
  it("requires a valid pipe path and WebSocket upgrade", async (context) => {
    const { ticket, request } = relay.session(context);
    const url = ticket.url("client");
    expect((await request(url, false)).status).toBe(426);
    url.pathname = "/v1/pipes/too-short";
    expect((await request(url)).status).toBe(404);
  });

  it("requires an unambiguous client or host role", async (context) => {
    const { ticket, request } = relay.session(context);
    const invalid = ticket.url("client");
    invalid.searchParams.set("role", "admin");
    expect((await request(invalid)).status).toBe(400);
    const ambiguous = ticket.url("client");
    ambiguous.searchParams.append("role", "host");
    expect((await request(ambiguous)).status).toBe(400);
  });
});

describe("signed tunnel grants", () => {
  it("denies unsigned and forged grants without reserving the client slot", async (context) => {
    const { ticket, request, pair } = relay.session(context);
    const unsigned = ticket.url("client");
    unsigned.searchParams.delete("sig");
    expect((await request(unsigned)).status).toBe(401);
    expect((await request(grant(3600, ticket.id).url("client"))).status).toBe(
      401,
    );
    await pair();
  });

  it("rejects a different encoding of the same signature bytes", async (context) => {
    const { ticket, request } = relay.session(context);
    const url = ticket.url("client");
    const sig = url.searchParams.get("sig");
    if (!sig) throw new Error("Expected a signed grant");
    const alphabet =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    // Flip an unused padding bit in the last base64url digit of the 32-byte HMAC.
    const last = alphabet.indexOf(sig.slice(-1));
    url.searchParams.set("sig", sig.slice(0, -1) + alphabet.charAt(last ^ 1));
    expect((await request(url)).status).toBe(401);
  });

  it("prevents replay across pipes or roles in either direction", async (context) => {
    const { ticket, request } = relay.session(context);
    const other = ticket.url("client");
    other.pathname = `/v1/pipes/${pipeId()}`;
    expect((await request(other)).status).toBe(401);
    for (const role of ["client", "host"] as const) {
      const url = ticket.url(role);
      url.searchParams.set("role", role === "client" ? "host" : "client");
      expect((await request(url)).status).toBe(401);
    }
  });

  it("binds the identity, destination and expiry to the signature", async (context) => {
    const { ticket, request } = relay.session(context);
    for (const [field, value] of Object.entries({
      sub: "org_other:user_alice",
      port: "2",
      exp: String(ticket.expires - 600),
    })) {
      const url = ticket.url("client");
      url.searchParams.set(field, value);
      expect((await request(url)).status, field).toBe(401);
    }
  });

  it("rejects incomplete or ambiguous signed parameters", async (context) => {
    const { ticket, request } = relay.session(context);
    for (const field of ["mode", "port", "sub"]) {
      const url = ticket.url("client");
      url.searchParams.delete(field);
      expect((await request(url)).status, field).toBe(401);
    }
    for (const [field, value] of Object.entries({
      exp: "123",
      sub: "org_other:user_alice",
    })) {
      const url = ticket.url("client");
      url.searchParams.append(field, value);
      expect((await request(url)).status, field).toBe(401);
    }
  });

  it("rejects expired or excessively long grants even with a valid signature", async (context) => {
    const { ticket, request } = relay.session(context);
    const now = Math.floor(Date.now() / 1000);
    for (const expires of [now, now + 4200]) {
      expect((await request(ticket.url("client", { expires }))).status).toBe(
        401,
      );
    }
  });

  it("requires one organization and one user even for signed subjects", async (context) => {
    const { ticket, request } = relay.session(context);
    for (const subject of [
      "org_only",
      "org_a:user_b:extra",
      ":user_only",
      "org_a:bad user",
    ]) {
      expect(
        (await request(ticket.url("client", { subject }))).status,
        subject,
      ).toBe(401);
    }
  });
});
