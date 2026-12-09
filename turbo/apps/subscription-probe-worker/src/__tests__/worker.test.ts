import { describe, expect, it, vi } from "vitest";
import {
  handleProbeWorkerFetch,
  type ContainerFetcher,
  type ProbeHandlerEnv,
} from "../handler";

const TEST_SECRET = "a".repeat(64);

function makeEnv(secret: string | undefined = TEST_SECRET): ProbeHandlerEnv {
  return {
    SUBSCRIPTION_PROBE_SECRET: secret,
  };
}

const unusedContainer = (): ContainerFetcher => {
  throw new Error("Container should not be invoked");
};

describe("subscription-probe-worker fetch handler", () => {
  it("responds to unauthenticated /healthz", async () => {
    const res = await handleProbeWorkerFetch(
      new Request("https://probe.example/healthz"),
      makeEnv(undefined),
      unusedContainer,
    );
    expect(res.status).toBe(200);
    await expect(res.json()).resolves.toEqual({ ok: true });
  });

  it("rejects unauthorized or malformed bearer tokens", async () => {
    const resMissing = await handleProbeWorkerFetch(
      new Request("https://probe.example/v1/probe/usage", {
        method: "POST",
        body: JSON.stringify({ provider: "antigravity", accessToken: "tok" }),
      }),
      makeEnv(),
      unusedContainer,
    );
    expect(resMissing.status).toBe(401);

    const resWrong = await handleProbeWorkerFetch(
      new Request("https://probe.example/v1/probe/usage", {
        method: "POST",
        headers: { authorization: `Bearer ${"b".repeat(64)}` },
        body: JSON.stringify({ provider: "antigravity", accessToken: "tok" }),
      }),
      makeEnv(),
      unusedContainer,
    );
    expect(resWrong.status).toBe(401);
  });

  it("rejects invalid payloads before invoking container", async () => {
    const containerFetch = vi.fn<ContainerFetcher["fetch"]>();
    const res = await handleProbeWorkerFetch(
      new Request("https://probe.example/v1/probe/usage", {
        method: "POST",
        headers: {
          authorization: `Bearer ${TEST_SECRET}`,
          "content-type": "application/json",
        },
        body: JSON.stringify({
          provider: "codex-oauth-token",
          accessToken: "tok",
        }),
      }),
      makeEnv(),
      () => {
        return { fetch: containerFetch };
      },
    );
    expect(res.status).toBe(400);
    expect(containerFetch).not.toHaveBeenCalled();
  });

  it("forwards validated usage probe requests to a container slot", async () => {
    const receivedSlots: string[] = [];
    const containerFetch = vi.fn<ContainerFetcher["fetch"]>(async (req) => {
      const body = await req.json();
      expect(req.url).toBe("http://container/v1/probe/usage");
      expect(body).toEqual({
        provider: "antigravity",
        accessToken: "ya29.test-token",
      });
      return Response.json({
        status: "ok",
        snapshot: {
          subscriptionUsage: { fiveHour: null, weekly: null },
        },
      });
    });

    const res = await handleProbeWorkerFetch(
      new Request("https://probe.example/v1/probe/usage", {
        method: "POST",
        headers: {
          authorization: `Bearer ${TEST_SECRET}`,
          "content-type": "application/json",
        },
        body: JSON.stringify({
          provider: "antigravity",
          accessToken: "ya29.test-token",
        }),
      }),
      makeEnv(),
      (slot) => {
        receivedSlots.push(slot);
        return { fetch: containerFetch };
      },
    );

    expect(res.status).toBe(200);
    expect(receivedSlots[0]).toMatch(/^probe-slot-[0-3]$/);
    await expect(res.json()).resolves.toMatchObject({ status: "ok" });
  });

  it("forwards validated codex reset credit consume requests to a container slot", async () => {
    const containerFetch = vi.fn<ContainerFetcher["fetch"]>(async (req) => {
      expect(req.url).toBe(
        "http://container/v1/probe/codex-reset-credit/consume",
      );
      expect(await req.json()).toEqual({
        accessToken: "eyJ.test",
        accountId: "acct_123",
        idempotencyKey: "idem-1",
      });
      return Response.json({ status: "ok", outcome: "reset", snapshot: null });
    });

    const res = await handleProbeWorkerFetch(
      new Request("https://probe.example/v1/probe/codex-reset-credit/consume", {
        method: "POST",
        headers: {
          authorization: `Bearer ${TEST_SECRET}`,
          "content-type": "application/json",
        },
        body: JSON.stringify({
          accessToken: "eyJ.test",
          accountId: "acct_123",
          idempotencyKey: "idem-1",
        }),
      }),
      makeEnv(),
      () => {
        return { fetch: containerFetch };
      },
    );

    expect(res.status).toBe(200);
    await expect(res.json()).resolves.toEqual({
      status: "ok",
      outcome: "reset",
      snapshot: null,
    });
  });
});
