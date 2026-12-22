import { HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { mockNow, now } from "../../../lib/time";
import {
  createCodexExpiryFixture,
  credentials,
  expectExpiry,
  expiryResponse,
  upstream,
} from "./helpers/codex-reset-credit-expiry";

const context = testContext();
const codexOwner = createCodexExpiryFixture(context);

/** The details endpoint fails with the given status while usage still reports two credits. */
async function failingDetailsOwner(status: 401 | 500) {
  const control = upstream();
  control.usage = () => {
    return HttpResponse.json({
      rate_limit_reset_credits: { available_count: 2 },
    });
  };
  control.details = () => {
    return HttpResponse.json({ error: "unexpected" }, { status });
  };
  const owner = await codexOwner();
  return { control, owner };
}

describe("Codex expiry metadata resilience", () => {
  it("codex-reset-credit-expiry-018 omits the expiry after an unexpected 401 failure and preserves the count", async () => {
    const { control, owner } = await failingDetailsOwner(401);

    const providers = await owner.list();

    expectExpiry(providers, null, 2);
    expect(control.detailsCalls).toBe(2);
  });

  it("codex-reset-credit-expiry-019 omits the expiry after an unexpected 500 failure and preserves the count", async () => {
    const { control, owner } = await failingDetailsOwner(500);

    const providers = await owner.list();

    expectExpiry(providers, null, 2);
    expect(control.detailsCalls).toBe(2);
  });

  it.each([
    {
      failure: "a network error",
      respond: () => {
        return HttpResponse.error();
      },
    },
    {
      failure: "invalid JSON",
      respond: () => {
        return HttpResponse.text("{");
      },
    },
    {
      failure: "invalid credit details",
      respond: () => {
        return HttpResponse.json({ credits: "invalid" });
      },
    },
  ])(
    "keeps the count and retries expiry after $failure",
    async ({ respond }) => {
      const control = upstream();
      const owner = await codexOwner();
      const validDetails = control.details;
      control.details = respond;
      expectExpiry(await owner.list(), null, 2);

      control.details = validDetails;
      expectExpiry(await owner.list(), control.expiry, 3);
      expect(control.detailsCalls).toBe(3);
    },
  );

  it.each([
    { status: 429, headers: { "Retry-After": "120" }, cooldownMs: 120_000 },
    { status: 503, headers: undefined, cooldownMs: 60_000 },
  ])(
    "respects the expiry cooldown after HTTP $status",
    async ({ status, headers, cooldownMs }) => {
      const start = now();
      mockNow(start);
      const control = upstream();
      const owner = await codexOwner();
      const validDetails = control.details;
      control.details = () => {
        return new HttpResponse(null, { status, headers });
      };
      expectExpiry(await owner.list(), null, 2);

      control.details = validDetails;
      mockNow(start + cooldownMs - 1);
      expectExpiry(await owner.list(), null, 3);
      expect(control.detailsCalls).toBe(2);

      mockNow(start + cooldownMs);
      expectExpiry(await owner.list(), control.expiry, 4);
    },
  );

  it("codex-reset-credit-expiry-002 omits past expiry both on a cache hit and in upstream details", async () => {
    const start = now();
    mockNow(start);
    const control = upstream();
    const expiry = new Date(start + 1000).toISOString();
    control.expiry = expiry;
    const owner = await codexOwner();

    const fresh = await owner.list();
    mockNow(start + 1000);
    const atExpiry = await owner.list();
    mockNow(start + 1000 + 5 * 60_000);
    const later = await owner.list();

    expectExpiry(fresh, expiry);
    expectExpiry(atExpiry, null);
    expectExpiry(later, null);
    expect(control.detailsCalls).toBe(3);
  });

  it("applies a 60-second cooldown after reset-credit expiry 401 and clears it immediately on credential rotation", async () => {
    const start = Date.UTC(2030, 0, 9, 12, 0, 0);
    mockNow(start);
    const { control, owner } = await failingDetailsOwner(401);

    // First account list observes 401 and arms the 60-second cooldown.
    const rejected = await owner.list();
    expectExpiry(rejected, null, 2);
    expect(control.detailsCalls).toBe(2);

    // Repeated read within 60 seconds with the same credential skips the details endpoint.
    mockNow(start + 30_000);
    const cooledDown = await owner.list();
    expectExpiry(cooledDown, null, 2);
    expect(control.detailsCalls).toBe(2);

    // After 60 seconds elapse, details retries and surfaces a valid expiry.
    mockNow(start + 60_000);
    const recoveredExpiry = new Date(start + 2 * 3_600_000).toISOString();
    control.details = () => {
      return expiryResponse(recoveredExpiry);
    };
    const retried = await owner.list();
    expectExpiry(retried, recoveredExpiry, 2);
    expect(control.detailsCalls).toBe(3);

    // Arm 401 cooldown again after the 5-minute TTL expires, then rotate credentials within 60s.
    mockNow(start + 60_000 + 5 * 60_000);
    control.details = () => {
      return HttpResponse.json({ error: "unauthorized" }, { status: 401 });
    };
    const rejectedAgain = await owner.list();
    expectExpiry(rejectedAgain, null, 2);
    expect(control.detailsCalls).toBe(4);

    // Reconnecting with a new access token clears the 401 cooldown immediately (within 60s).
    mockNow(start + 60_000 + 5 * 60_000 + 10_000);
    const rotatedExpiry = new Date(start + 4 * 3_600_000).toISOString();
    control.details = () => {
      return expiryResponse(rotatedExpiry);
    };
    await owner.connect(credentials(owner.auth.accountId));
    const afterRotate = await owner.list();
    expectExpiry(afterRotate, rotatedExpiry, 2);
    expect(control.detailsCalls).toBe(6);
  });
});
