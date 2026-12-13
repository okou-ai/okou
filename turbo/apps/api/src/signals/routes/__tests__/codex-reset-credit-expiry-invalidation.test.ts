import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import {
  createCodexExpiryFixture,
  credentials,
  expiryResponse,
  expectExpiry,
  upstream,
} from "./helpers/codex-reset-credit-expiry";

const context = testContext();
const codexOwner = createCodexExpiryFixture(context);

interface ConsumeRequest {
  readonly accountId: string | null;
  readonly body: unknown;
}

/** ChatGPT's consume endpoint drops the connection after receiving the request. */
function failingConsume(): ConsumeRequest[] {
  const requests: ConsumeRequest[] = [];
  server.use(
    http.post(
      "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
      async ({ request }) => {
        requests.push({
          accountId: request.headers.get("chatgpt-account-id"),
          body: await request.json(),
        });
        return HttpResponse.error();
      },
    ),
  );
  return requests;
}

/** Consumes after a cached read while upstream drops the consume connection. */
async function consumeWithAmbiguousFailure(accountRoute: boolean) {
  const control = upstream();
  const owner = await codexOwner({ accountRoute });
  expectExpiry(await owner.list(), control.expiry);
  const requests = failingConsume();

  const consumed = await owner.consume();
  control.expiry = new Date(now() + 7_200_000).toISOString();
  const providers = await owner.list();
  return { control, owner, requests, consumed, providers };
}

/** Reconnects after a cached read while upstream moves the expiry. */
async function reconnectAfterCachedRead(sameAccount: boolean) {
  const control = upstream();
  const owner = await codexOwner();
  expectExpiry(await owner.list(), control.expiry);
  control.expiry = new Date(now() + 7_200_000).toISOString();

  await owner.connect(
    sameAccount ? credentials(owner.auth.accountId) : credentials(),
  );
  const providers = await owner.list();
  return { control, providers };
}

describe("Codex expiry invalidation and identity isolation", () => {
  it("does not join an expired account read for the next credit expiry", async () => {
    const start = now();
    mockNow(start);
    const control = upstream();
    const owner = await codexOwner();
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    const oldExpiry = control.expiry;
    control.details = async () => {
      entered.resolve();
      await release.promise;
      return expiryResponse(oldExpiry);
    };
    const previous = owner.list();
    await entered.promise;

    mockNow(start + 31_000);
    const nextExpiry = new Date(start + 7_200_000).toISOString();
    control.details = () => {
      return expiryResponse(nextExpiry);
    };
    control.usage = () => {
      release.resolve();
      return HttpResponse.json({
        rate_limit_reset_credits: { available_count: 1 },
      });
    };
    const [, current] = await Promise.all([previous, owner.list()]);
    expectExpiry(current, nextExpiry, 1);
    expectExpiry(await owner.list(), nextExpiry, 1);
    expect(control.detailsCalls).toBe(3);
  });

  it("respects Retry-After when the published expiry loses freshness", async () => {
    const start = now();
    mockNow(start);
    const control = upstream();
    const owner = await codexOwner();
    expectExpiry(await owner.list(), control.expiry);

    const expired = start + 5 * 60_000;
    mockNow(expired);
    control.details = () => {
      return new HttpResponse(null, {
        status: 429,
        headers: { "Retry-After": "120" },
      });
    };
    expectExpiry(await owner.list(), null);
    const nextExpiry = new Date(start + 7_200_000).toISOString();
    control.details = () => {
      return expiryResponse(nextExpiry);
    };
    mockNow(expired + 119_999);
    expectExpiry(await owner.list(), null);
    expect(control.detailsCalls).toBe(3);
    mockNow(expired + 120_000);
    expectExpiry(await owner.list(), nextExpiry);
    expect(control.detailsCalls).toBe(4);
  });

  it("reads a new expiry when credits return after a confirmed zero", async () => {
    const control = upstream();
    let count = 1;
    control.usage = () => {
      return HttpResponse.json({
        rate_limit_reset_credits: { available_count: count },
      });
    };
    const owner = await codexOwner();
    expectExpiry(await owner.list(), control.expiry, 1);
    count = 0;
    expectExpiry(await owner.list(), null, 0);
    expect(control.detailsCalls).toBe(2);

    count = 1;
    control.expiry = new Date(now() + 7_200_000).toISOString();
    expectExpiry(await owner.list(), control.expiry, 1);
    expectExpiry(await owner.list(), control.expiry, 1);
    expect(control.detailsCalls).toBe(3);
  });

  it("codex-reset-credit-expiry-invalidation-001 invalidates the expiry after an ambiguous consume failure on the provider-type route", async () => {
    const { control, owner, requests, consumed, providers } =
      await consumeWithAmbiguousFailure(false);

    expect(consumed.status).toBe(500);
    expect(requests).toStrictEqual([
      {
        accountId: owner.auth.accountId,
        body: { redeem_request_id: expect.any(String) },
      },
    ]);
    expectExpiry(providers, control.expiry);
    expect(control.detailsCalls).toBe(3);
  });

  it("codex-reset-credit-expiry-invalidation-002 invalidates the expiry after an ambiguous consume failure on the account route", async () => {
    const { control, owner, requests, consumed, providers } =
      await consumeWithAmbiguousFailure(true);

    expect(consumed.status).toBe(500);
    expect(requests).toStrictEqual([
      {
        accountId: owner.auth.accountId,
        body: { redeem_request_id: expect.any(String) },
      },
    ]);
    expectExpiry(providers, control.expiry);
    expect(control.detailsCalls).toBe(3);
  });

  it("codex-reset-credit-expiry-invalidation-011 does not reuse the expiry after the credential changes", async () => {
    const { control, providers } = await reconnectAfterCachedRead(true);

    expectExpiry(providers, control.expiry);
    expect(control.detailsCalls).toBe(4);
  });

  it("codex-reset-credit-expiry-invalidation-012 does not reuse the expiry after the account changes", async () => {
    const { control, providers } = await reconnectAfterCachedRead(false);

    expectExpiry(providers, control.expiry);
    expect(control.detailsCalls).toBe(4);
  });
});
