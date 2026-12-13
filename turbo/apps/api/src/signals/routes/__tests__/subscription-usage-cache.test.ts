import { randomUUID } from "node:crypto";
import { cronRefreshCodexTokensContract } from "@okouai/api-contracts/contracts/cron";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { cronRefreshCodexTokensRoutes } from "../cron-refresh-codex-tokens";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { createRouteMocks } from "./helpers/route-test";
import { credentials as codexCredentials } from "./helpers/codex-reset-credit-expiry";
import { createBddApi } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockClaudeCodeTokenEndpoint,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";

const CACHE_TTL_MS = 5 * 60 * 1000;

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const routes = Object.freeze([
  ...cronRefreshCodexTokensRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProvidersListRoutes,
  ...meModelProvidersUpsertRoutes,
  ...meModelProviderAccountRoutes,
]);

function app() {
  return setupApp({ context, routes });
}

async function firstProvider() {
  const response = await accept(
    app()(personalModelProvidersMainContract).list({ headers }),
    [200],
  );
  return response.body.modelProviders[0];
}

async function firstSubscription(force = false) {
  const response = await accept(
    app()(thirdPartySubscriptionsMainContract).list({
      headers,
      ...(force ? { query: { refresh: "true" as const } } : {}),
    }),
    [200],
  );
  return response.body.subscriptions[0];
}

async function connectCodexAccount(
  actor: ReturnType<ReturnType<typeof createBddApi>["user"]>,
  accountId: string,
) {
  mockCodexDeviceAuthProvider({ accountId });
  const device = createAuthDeviceApiActions(context);
  const started = await device.requestCodexStart(actor, "personal", [200], {
    mode: "add",
  });
  if (started.status !== 200) {
    throw new Error("Expected Codex device auth to start");
  }
  const completed = await device.requestCodexComplete(
    actor,
    started.body.sessionToken,
    [200],
  );
  if (!("status" in completed.body) || completed.body.status !== "complete") {
    throw new Error("Expected Codex device auth to complete");
  }
  return completed.body.provider.id;
}

function mockCodexRateLimits(limits: readonly Record<string, unknown>[]) {
  let reads = 0;
  server.use(
    http.get("https://chatgpt.com/backend-api/wham/usage", () => {
      const rateLimit = limits[reads];
      reads += 1;
      return HttpResponse.json({ rate_limit: rateLimit });
    }),
  );
  return () => {
    return reads;
  };
}

describe("DB-backed subscription usage cache", () => {
  it("serves cached usage within 5 minutes, refreshes after TTL, and supports force refresh", async () => {
    const start = Date.UTC(2030, 0, 1, 12, 0, 0);
    mockNow(start);
    const actor = createBddApi(context).user({
      orgId: `org_usage_cache_${randomUUID()}`,
    });
    const codexAccountId = `codex-cache-${randomUUID()}`;

    let codexUsageCalls = 0;
    let codexUsedPercent = 20;
    let codexCreditBalance = "500.0000";
    let claudeUsageCalls = 0;
    let claudeUsedPercent = 15;

    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        codexUsageCalls += 1;
        return HttpResponse.json({
          plan_type: "pro",
          credits: {
            has_credits: true,
            unlimited: false,
            balance: codexCreditBalance,
          },
          rate_limit_reset_credits: { available_count: 2 },
          rate_limit: {
            primary_window: {
              used_percent: codexUsedPercent,
              limit_window_seconds: 18_000,
              reset_at: 1_900_000_000,
            },
          },
        });
      }),
      http.get(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        () => {
          return HttpResponse.json({
            credits: [
              {
                status: "available",
                expires_at: new Date(start + 60_000).toISOString(),
              },
            ],
          });
        },
      ),
    );
    mockClaudeCodeTokenEndpoint({
      accountEmail: actor.email,
      organizationName: `Workspace ${randomUUID()}`,
    });
    server.use(
      http.get("https://api.anthropic.com/api/oauth/usage", () => {
        claudeUsageCalls += 1;
        return HttpResponse.json({
          five_hour: {
            utilization: claudeUsedPercent,
            resets_at: "2030-01-01T17:00:00.000Z",
          },
        });
      }),
    );

    const codexId = await connectCodexAccount(actor, codexAccountId);
    const claudeConnected = await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: `sk-ant-oat-${randomUUID()}`,
        },
      }),
      [201],
    );
    const claudeId = claudeConnected.body.provider.id;
    const baselineCodexCalls = codexUsageCalls;

    // 1. First read misses cache, hits upstream, and returns cachedAt.
    const first = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(codexUsageCalls).toBe(baselineCodexCalls + 1);
    expect(claudeUsageCalls).toBe(1);
    expect(first.body.subscriptions).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: codexId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 20 }),
          }),
          subscriptionCredits: { balance: 500, unlimited: false },
          subscriptionResetCredits: 2,
          subscriptionResetCreditsNextExpiresAt: new Date(
            start + 60_000,
          ).toISOString(),
          subscriptionUsageCachedAt: new Date(start).toISOString(),
        }),
        expect.objectContaining({
          id: claudeId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 15 }),
          }),
          subscriptionUsageCachedAt: new Date(start).toISOString(),
        }),
      ]),
    );

    expect(
      first.body.subscriptions.find((account) => {
        return account.id === claudeId;
      }),
    ).not.toHaveProperty("subscriptionCredits");

    // 2. Within 5 minutes (even after reset-credit expiry passes), cache hits
    //    without calling upstream and drops the expired reset-credit date.
    codexUsedPercent = 80;
    codexCreditBalance = "100.0000";
    claudeUsedPercent = 90;
    mockNow(start + CACHE_TTL_MS - 1);
    const cached = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(codexUsageCalls).toBe(baselineCodexCalls + 1);
    expect(claudeUsageCalls).toBe(1);
    expect(cached.body.subscriptions).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: codexId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 20 }),
          }),
          subscriptionCredits: { balance: 500, unlimited: false },
          subscriptionResetCreditsNextExpiresAt: null,
          subscriptionUsageCachedAt: new Date(start).toISOString(),
        }),
        expect.objectContaining({
          id: claudeId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 15 }),
          }),
          subscriptionUsageCachedAt: new Date(start).toISOString(),
        }),
      ]),
    );

    // 3. Force refresh bypasses a warm cache and updates the DB snapshot.
    const forceTime = start + CACHE_TTL_MS - 1;
    const forced = await accept(
      app()(thirdPartySubscriptionsMainContract).list({
        headers,
        query: { refresh: "true" },
      }),
      [200],
    );
    expect(codexUsageCalls).toBe(baselineCodexCalls + 2);
    expect(claudeUsageCalls).toBe(2);
    expect(forced.body.subscriptions).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: codexId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 80 }),
          }),
          subscriptionCredits: { balance: 100, unlimited: false },
          subscriptionUsageCachedAt: new Date(forceTime).toISOString(),
        }),
        expect.objectContaining({
          id: claudeId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 90 }),
          }),
          subscriptionUsageCachedAt: new Date(forceTime).toISOString(),
        }),
      ]),
    );

    // 4. Subsequent normal read hits the refreshed snapshot.
    codexUsedPercent = 95;
    claudeUsedPercent = 99;
    mockNow(forceTime + 10_000);
    const afterForce = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(codexUsageCalls).toBe(baselineCodexCalls + 2);
    expect(claudeUsageCalls).toBe(2);
    expect(afterForce.body.subscriptions).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: codexId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 80 }),
          }),
          subscriptionUsageCachedAt: new Date(forceTime).toISOString(),
        }),
      ]),
    );

    // 5. After 5-minute TTL elapses, normal read refreshes from upstream.
    const expiredTime = forceTime + CACHE_TTL_MS;
    mockNow(expiredTime);
    const expired = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(codexUsageCalls).toBe(baselineCodexCalls + 3);
    expect(claudeUsageCalls).toBe(3);
    expect(expired.body.subscriptions).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: codexId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 95 }),
          }),
          subscriptionUsageCachedAt: new Date(expiredTime).toISOString(),
        }),
        expect.objectContaining({
          id: claudeId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 99 }),
          }),
          subscriptionUsageCachedAt: new Date(expiredTime).toISOString(),
        }),
      ]),
    );
  });

  it("does not cache upstream failures and invalidates cache on reset-credit consumption and credential update", async () => {
    const start = Date.UTC(2030, 0, 2, 12, 0, 0);
    mockNow(start);
    const actor = createBddApi(context).user({
      orgId: `org_usage_invalidation_${randomUUID()}`,
    });
    const codexAccountId = `codex-inv-${randomUUID()}`;

    let codexUsageCalls = 0;
    let codexAvailable = false;
    let codexUsedPercent = 50;
    const weeklyResetSeconds = 1_900_000_000;
    const weeklyResetIso = new Date(weeklyResetSeconds * 1000).toISOString();

    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        codexUsageCalls += 1;
        if (!codexAvailable) {
          return HttpResponse.json(
            { error: "service_unavailable" },
            { status: 503 },
          );
        }
        return HttpResponse.json({
          plan_type: "pro",
          rate_limit_reset_credits: { available_count: 1 },
          rate_limit: {
            primary_window: {
              used_percent: codexUsedPercent,
              limit_window_seconds: 18_000,
              reset_at: codexUsedPercent === 0 ? null : weeklyResetSeconds,
            },
            ...(codexUsedPercent === 0
              ? {}
              : {
                  secondary_window: {
                    used_percent: codexUsedPercent,
                    limit_window_seconds: 604_800,
                    reset_at: weeklyResetSeconds,
                  },
                }),
          },
        });
      }),
      http.post(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
        () => {
          return HttpResponse.json({ code: "reset" });
        },
      ),
    );

    const codexId = await connectCodexAccount(actor, codexAccountId);
    const callsAfterConnect = codexUsageCalls;

    // 1. Failed upstream fetch is not cached and reports subscriptionUsageCachedAt: null.
    const failed = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(codexUsageCalls).toBe(callsAfterConnect + 1);
    expect(failed.body.subscriptions[0]).toMatchObject({
      id: codexId,
      subscriptionCredits: null,
      subscriptionUsageCachedAt: null,
    });

    // 2. Next read retries immediately once upstream recovers.
    codexAvailable = true;
    const recovered = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(codexUsageCalls).toBe(callsAfterConnect + 2);
    expect(recovered.body.subscriptions[0]).toMatchObject({
      id: codexId,
      subscriptionUsage: expect.objectContaining({
        fiveHour: expect.objectContaining({ usedPercent: 50 }),
      }),
      subscriptionUsageCachedAt: new Date(now()).toISOString(),
    });

    // 3. Consuming a reset credit invalidates the DB cache immediately.
    codexUsedPercent = 0;
    mockNow(start + 1000);
    await accept(
      app()(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
        headers,
        params: { id: codexId },
        body: { idempotencyKey: randomUUID() },
      }),
      [200],
    );
    const afterReset = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(codexUsageCalls).toBe(callsAfterConnect + 3);
    expect(afterReset.body.subscriptions[0]).toMatchObject({
      id: codexId,
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: weeklyResetIso,
      subscriptionUsage: expect.objectContaining({
        fiveHour: expect.objectContaining({ usedPercent: 0 }),
      }),
      subscriptionUsageCachedAt: new Date(start + 1000).toISOString(),
    });

    // 4. Reconnecting / updating credentials clears the cached usage snapshot.
    mockClaudeCodeTokenEndpoint({
      accountEmail: actor.email,
      organizationName: `Workspace ${randomUUID()}`,
    });
    let claudeUsed = 33;
    let claudeCalls = 0;
    server.use(
      http.get("https://api.anthropic.com/api/oauth/usage", () => {
        claudeCalls += 1;
        return HttpResponse.json({
          five_hour: {
            utilization: claudeUsed,
            resets_at: "2030-01-02T17:00:00.000Z",
          },
        });
      }),
    );
    const claudeFirst = await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: `sk-ant-oat-${randomUUID()}`,
        },
      }),
      [201],
    );
    await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(claudeCalls).toBe(1);

    claudeUsed = 5;
    mockNow(start + 2000);
    await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: `sk-ant-oat-${randomUUID()}`,
        },
      }),
      [200],
    );
    const afterReconnect = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(claudeCalls).toBe(2);
    expect(
      afterReconnect.body.subscriptions.find((s) => {
        return s.id === claudeFirst.body.provider.id;
      }),
    ).toMatchObject({
      subscriptionUsage: expect.objectContaining({
        fiveHour: expect.objectContaining({ usedPercent: 5 }),
      }),
      subscriptionUsageCachedAt: new Date(start + 2000).toISOString(),
    });

    // 5. After TTL expiry and a 503 outage, the stored Codex reset pair remains untorn.
    codexAvailable = false;
    mockNow(start + 2000 + CACHE_TTL_MS);
    const codexOutageAfterReset = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(
      codexOutageAfterReset.body.subscriptions.find((s) => {
        return s.id === codexId;
      }),
    ).toMatchObject({
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: weeklyResetIso,
      subscriptionUsageCachedAt: null,
    });
  });

  it.each(["cold miss", "failed forced read", "partial forced read"] as const)(
    "joins an exact-account %s while refreshing a sibling independently",
    async (scenario) => {
      const actor = createBddApi(context).user();
      const first = randomUUID();
      const second = randomUUID();
      const id = await connectCodexAccount(actor, first);
      const otherId = await connectCodexAccount(actor, second);
      const force = scenario !== "cold miss";
      const failed = scenario === "failed forced read";
      const usedPercent = force ? 5 : 100;
      if (force) {
        server.use(
          http.get("https://chatgpt.com/backend-api/wham/usage", () => {
            return HttpResponse.json({
              rate_limit_reset_credits: { available_count: 0 },
              rate_limit: {
                primary_window: {
                  used_percent: 25,
                  limit_window_seconds: 18_000,
                },
              },
            });
          }),
        );
        await accept(
          app()(personalModelProvidersMainContract).list({ headers }),
          [200],
        );
      }
      const entered = createDeferredPromise<void>(context.signal);
      const release = createDeferredPromise<void>(context.signal);
      const requests: string[] = [];
      server.use(
        http.get(
          "https://chatgpt.com/backend-api/wham/usage",
          async ({ request }) => {
            const account = request.headers.get("chatgpt-account-id") ?? "";
            requests.push(account);
            if (account === first) {
              entered.resolve();
              await release.promise;
              if (failed) {
                return new HttpResponse(null, { status: 503 });
              }
            } else {
              release.resolve();
            }
            return HttpResponse.json({
              rate_limit: {
                primary_window: {
                  used_percent: account === first ? usedPercent : 0,
                  limit_window_seconds: 18_000,
                },
              },
            });
          },
        ),
      );
      const detail = accept(
        app()(personalSubscriptionsContract).get({ headers, params: { id } }),
        [200],
      );
      await entered.promise;
      const list = await accept(
        app()(thirdPartySubscriptionsMainContract).list({
          headers,
          ...(force ? { query: { refresh: "true" as const } } : {}),
        }),
        [200],
      );
      const single = await detail;
      if (failed) {
        expect(single.body.subscriptionUsage).toBeNull();
      } else {
        expect(single.body.subscriptionUsage?.fiveHour?.usedPercent).toBe(
          usedPercent,
        );
      }
      expect(list.body.subscriptions).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            id,
            subscriptionUsage: single.body.subscriptionUsage,
            subscriptionUsageCachedAt: single.body.subscriptionUsageCachedAt,
            ...(force ? { subscriptionResetCredits: 0 } : {}),
          }),
          expect.objectContaining({
            id: otherId,
            subscriptionUsage: expect.objectContaining({
              fiveHour: expect.objectContaining({ remainingPercent: 100 }),
            }),
          }),
        ]),
      );
      const cached = await accept(
        app()(personalModelProvidersMainContract).list({ headers }),
        [200],
      );
      expect(
        cached.body.modelProviders.find((item) => {
          return item.id === id;
        })?.subscriptionUsage?.fiveHour?.usedPercent,
      ).toBe(failed ? 25 : usedPercent);
      expect(requests).toStrictEqual([first, second]);
    },
  );

  it.each([
    ["activate", "pending"],
    ["disconnect", "pending"],
    ["activate", "cached"],
    ["disconnect", "cached"],
  ] as const)(
    "returns the current selection after %s while a sibling loads and the first read is %s",
    async (action, firstRead) => {
      const actor = createBddApi(context).user();
      const first = randomUUID();
      const second = randomUUID();
      const firstId = await connectCodexAccount(actor, first);
      const secondId = await connectCodexAccount(actor, second);
      const firstStarted = createDeferredPromise<void>(context.signal);
      const secondStarted = createDeferredPromise<void>(context.signal);
      const release = createDeferredPromise<void>(context.signal);
      const requests: string[] = [];
      server.use(
        http.get(
          "https://chatgpt.com/backend-api/wham/usage",
          async ({ request }) => {
            const account = request.headers.get("chatgpt-account-id") ?? "";
            requests.push(account);
            const isFirst = account === first;
            (isFirst ? firstStarted : secondStarted).resolve();
            if (!isFirst || firstRead === "pending") {
              await release.promise;
            }
            return HttpResponse.json({
              rate_limit: {
                primary_window: {
                  limit_window_seconds: 18_000,
                  used_percent: isFirst ? 80 : 30,
                },
              },
            });
          },
        ),
      );
      const detail = accept(
        app()(personalSubscriptionsContract).get({
          headers,
          params: { id: firstId },
        }),
        [200, 404],
      );
      await firstStarted.promise;
      if (firstRead === "cached") {
        await detail;
      }
      const list = accept(
        app()(thirdPartySubscriptionsMainContract).list({ headers }),
        [200],
      );
      await secondStarted.promise;
      const accounts = app()(personalModelProviderAccountsByIdContract);
      if (action === "activate") {
        await accept(
          accounts.activate({ headers, params: { id: secondId }, body: {} }),
          [200],
        );
      } else {
        await accept(
          accounts.delete({ headers, params: { id: firstId } }),
          [204],
        );
      }
      release.resolve();
      const [single, listed] = await Promise.all([detail, list]);
      const active = {
        id: secondId,
        isActive: true,
        subscriptionUsage: { fiveHour: { remainingPercent: 70 } },
      };
      const inactive = {
        id: firstId,
        isActive: false,
        subscriptionUsage: { fiveHour: { remainingPercent: 20 } },
      };
      const expected = action === "activate" ? [active, inactive] : [active];
      expect(listed.body.subscriptions).toMatchObject(expected);
      if (firstRead === "cached") {
        expect(single).toMatchObject({
          status: 200,
          body: { id: firstId, isActive: true },
        });
      } else if (action === "activate") {
        expect(single).toMatchObject({ status: 200, body: inactive });
      } else {
        expect(single.status).toBe(404);
      }
      const cached = await accept(
        app()(personalModelProvidersMainContract).list({ headers }),
        [200],
      );
      expect(cached.body.modelProviders).toMatchObject(expected);
      expect(requests).toStrictEqual([first, second]);
    },
  );

  it("shows a newly activated account without probing it mid-list", async () => {
    const actor = createBddApi(context).user();
    const first = randomUUID();
    const second = randomUUID();
    const firstId = await connectCodexAccount(actor, first);
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    const requests: string[] = [];
    server.use(
      http.get(
        "https://chatgpt.com/backend-api/wham/usage",
        async ({ request }) => {
          const account = request.headers.get("chatgpt-account-id") ?? "";
          requests.push(account);
          if (account === first) {
            entered.resolve();
            await release.promise;
          }
          return HttpResponse.json({
            rate_limit: {
              primary_window: {
                limit_window_seconds: 18_000,
                used_percent: account === first ? 80 : 30,
              },
            },
          });
        },
      ),
    );

    const listing = accept(
      app()(personalModelProvidersMainContract).list({ headers }),
      [200],
    );
    await entered.promise;
    expect(requests).toStrictEqual([first]);
    const secondId = await connectCodexAccount(actor, second);
    // Device sign-in can fetch its own metadata before activation.
    const afterSignIn = [...requests];
    await accept(
      app()(personalModelProviderAccountsByIdContract).activate({
        headers,
        params: { id: secondId },
        body: {},
      }),
      [200],
    );
    release.resolve();
    expect((await listing).body.modelProviders).toMatchObject([
      { id: secondId, isActive: true, subscriptionUsageCachedAt: null },
      {
        id: firstId,
        isActive: false,
        subscriptionUsage: { fiveHour: { remainingPercent: 20 } },
      },
    ]);
    expect(requests).toStrictEqual(afterSignIn);
    await expect(firstSubscription()).resolves.toMatchObject({
      id: secondId,
      isActive: true,
      subscriptionUsage: { fiveHour: { remainingPercent: 70 } },
    });
    expect(requests).toStrictEqual([...afterSignIn, second]);
  });

  it.each(["cold", "same timestamp"] as const)(
    "keeps a joined measurement through later failed refreshes while a sibling loads (%s)",
    async (scenario) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start - 1);
      const actor = createBddApi(context).user();
      const first = randomUUID();
      const id = await connectCodexAccount(actor, first);
      const timestamp = new Date(start).toISOString();
      if (scenario === "same timestamp") {
        // Two forced reads advance the public timestamp to the exact
        // instant when the next ordinary read will refresh the window.
        const exhausted = {
          primary_window: { used_percent: 100, reset_at: start / 1000 },
        };
        mockCodexRateLimits([exhausted, exhausted]);
        await firstSubscription(true);
        await expect(firstSubscription(true)).resolves.toMatchObject({
          subscriptionUsage: { fiveHour: { remainingPercent: 0 } },
          subscriptionUsageCachedAt: timestamp,
        });
      }

      mockNow(start);
      const entered = createDeferredPromise<void>(context.signal);
      const siblingStarted = createDeferredPromise<void>(context.signal);
      const release = createDeferredPromise<void>(context.signal);
      const usageUrl = "https://chatgpt.com/backend-api/wham/usage";
      server.use(
        http.get(usageUrl, async ({ request }) => {
          if (request.headers.get("chatgpt-account-id") === first) {
            entered.resolve();
            await siblingStarted.promise;
          }
          return HttpResponse.json({
            rate_limit: { primary_window: { used_percent: 25 } },
          });
        }),
      );
      const winner = firstProvider();
      await entered.promise;
      const second = randomUUID();
      await connectCodexAccount(actor, second);
      const requests: string[] = [];
      server.use(
        http.get(usageUrl, async ({ request }) => {
          const account = request.headers.get("chatgpt-account-id") ?? "";
          requests.push(account);
          if (account === second) {
            siblingStarted.resolve();
            await release.promise;
            return HttpResponse.json({
              rate_limit: { primary_window: { used_percent: 40 } },
            });
          }
          return new HttpResponse(null, { status: 503 });
        }),
      );
      const joined = firstSubscription();
      const expected = {
        id,
        subscriptionUsage: { fiveHour: { remainingPercent: 75 } },
        subscriptionUsageCachedAt: timestamp,
      };
      const refreshAfterPublication = async () => {
        await expect(winner).resolves.toMatchObject(expected);
        // Neither later live read may claim the prior success as its own.
        for (let i = 0; i < 2; i++) {
          const detail = await accept(
            app()(personalSubscriptionsContract).get({
              headers,
              params: { id },
            }),
            [200],
          );
          expect(detail.body).toMatchObject({
            subscriptionUsage: null,
            subscriptionUsageCachedAt: null,
          });
        }
      };
      await refreshAfterPublication().finally(() => {
        release.resolve();
      });
      await expect(joined).resolves.toMatchObject(expected);
      await expect(firstProvider()).resolves.toMatchObject(expected);
      expect(requests).toStrictEqual([second, first, first]);
    },
  );

  it("keeps the weekly quota when a joined five-hour window resets while a sibling loads", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    const actor = createBddApi(context).user();
    const first = randomUUID();
    const second = randomUUID();
    const id = await connectCodexAccount(actor, first);
    await connectCodexAccount(actor, second);
    const entered = createDeferredPromise<void>(context.signal);
    const siblingStarted = createDeferredPromise<void>(context.signal);
    const published = createDeferredPromise<void>(context.signal);
    const requests: string[] = [];
    server.use(
      http.get(
        "https://chatgpt.com/backend-api/wham/usage",
        async ({ request }) => {
          const account = request.headers.get("chatgpt-account-id") ?? "";
          requests.push(account);
          if (account === second) {
            siblingStarted.resolve();
            await published.promise;
            mockNow(start + 1000);
          } else if (requests.length === 1) {
            entered.resolve();
            await siblingStarted.promise;
            return HttpResponse.json({
              rate_limit: {
                primary_window: {
                  used_percent: 100,
                  limit_window_seconds: 18_000,
                  reset_at: start / 1000 + 1,
                },
                secondary_window: {
                  used_percent: 30,
                  limit_window_seconds: 604_800,
                },
              },
            });
          }
          return HttpResponse.json({
            rate_limit: {
              primary_window: {
                used_percent: 10,
                limit_window_seconds: 18_000,
              },
            },
          });
        },
      ),
    );

    const detail = accept(
      app()(personalSubscriptionsContract).get({ headers, params: { id } }),
      [200],
    ).finally(() => {
      published.resolve();
    });
    await entered.promise;
    const [owner, joined] = await Promise.all([
      detail,
      accept(
        app()(thirdPartySubscriptionsMainContract).list({ headers }),
        [200],
      ),
    ]);
    const weekly = { remainingPercent: 70 };
    expect(owner.body.subscriptionUsage).toMatchObject({
      fiveHour: { remainingPercent: 0 },
      weekly,
    });
    expect(
      joined.body.subscriptions.find((row) => {
        return row.id === id;
      }),
    ).toMatchObject({
      subscriptionUsage: { fiveHour: null, weekly },
      subscriptionUsageCachedAt: new Date(start).toISOString(),
    });
    expect(requests).toStrictEqual([first, second]);

    const next = await accept(
      app()(personalModelProvidersMainContract).list({ headers }),
      [200],
    );
    expect(
      next.body.modelProviders.find((row) => {
        return row.id === id;
      })?.subscriptionUsage?.fiveHour?.remainingPercent,
    ).toBe(90);
    expect(requests).toStrictEqual([first, second, first]);
  });

  it("refreshes a window that reset while waiting for the same account's credit details", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const usageSent = createDeferredPromise<void>(context.signal);
    let reads = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        reads += 1;
        if (reads === 1) {
          usageSent.resolve();
        }
        return HttpResponse.json({
          rate_limit: {
            primary_window: {
              used_percent: reads === 1 ? 100 : 10,
              limit_window_seconds: 18_000,
              reset_at: start / 1000 + (reads === 1 ? 1 : 3600),
            },
            secondary_window: {
              used_percent: 30,
              limit_window_seconds: 604_800,
            },
          },
        });
      }),
      http.get(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        async () => {
          await usageSent.promise;
          mockNow(start + 1000);
          return HttpResponse.json({ credits: [] });
        },
      ),
    );

    const weekly = { remainingPercent: 70 };
    await expect(firstSubscription()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: null, weekly },
      subscriptionUsageCachedAt: new Date(start).toISOString(),
    });
    const current = {
      subscriptionUsage: { fiveHour: { remainingPercent: 90 }, weekly },
      subscriptionUsageCachedAt: new Date(start + 1000).toISOString(),
    };
    await expect(firstProvider()).resolves.toMatchObject(current);
    await expect(firstSubscription()).resolves.toMatchObject(current);
    expect(reads).toBe(2);
  });

  it.each(["percentage", "reset", "reset after a partial read"] as const)(
    "keeps only the replacement Codex window's %s",
    async (field) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      await connectCodexAccount(createBddApi(context).user(), randomUUID());
      const nextReset = start / 1000 + 120;
      const replacement =
        field === "percentage" ? { used_percent: 10 } : { reset_at: nextReset };
      const partial = field === "reset after a partial read";
      let reads = 0;
      server.use(
        http.get("https://chatgpt.com/backend-api/wham/usage", () => {
          reads += 1;
          if (partial && reads === 2) {
            return HttpResponse.json({
              rate_limit: { primary_window: { used_percent: 100 } },
            });
          }
          return HttpResponse.json({
            rate_limit: {
              primary_window:
                reads === 1
                  ? {
                      used_percent: 100,
                      limit_window_seconds: 3600,
                      reset_at: partial ? null : start / 1000 + 60,
                    }
                  : { limit_window_seconds: 18_000, ...replacement },
              secondary_window: {
                used_percent: 30,
                limit_window_seconds: 604_800,
                reset_at: start / 1000 + 86_400,
              },
            },
          });
        }),
      );
      const initial = await firstProvider();
      expect(initial?.subscriptionUsage?.fiveHour).toMatchObject({
        windowSeconds: 3600,
        remainingPercent: 0,
      });
      if (partial) {
        mockNow(start + 500);
        const interim = await firstSubscription(true);
        expect(interim?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(0);
      }
      mockNow(start + 1000);
      const updated = await firstSubscription(true);
      mockNow(start + 60_000);
      const cached = await firstProvider();
      for (const row of [updated, cached]) {
        expect(row?.subscriptionUsage?.fiveHour).toMatchObject({
          windowSeconds: 18_000,
          remainingPercent: field === "percentage" ? 90 : null,
          resetAt:
            field === "percentage"
              ? null
              : new Date(nextReset * 1000).toISOString(),
        });
      }
      expect(reads).toBe(partial ? 3 : 2);
    },
  );

  it.each(["alone", "with weekly quota"] as const)(
    "retires exhaustion when a duration learned from a later reset is replaced (%s)",
    async (scenario) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      await connectCodexAccount(createBddApi(context).user(), randomUUID());
      const replacementReset = start + 120_000;
      const withWeekly = scenario === "with weekly quota";
      let reads = 0;
      server.use(
        http.get("https://chatgpt.com/backend-api/wham/usage", () => {
          reads += 1;
          const primary = [
            { used_percent: 100 },
            { limit_window_seconds: 3600, reset_at: start / 1000 + 600 },
            { limit_window_seconds: 18_000, reset_at: replacementReset / 1000 },
          ];
          return HttpResponse.json({
            rate_limit: {
              primary_window: primary[reads - 1] ?? { used_percent: 10 },
              secondary_window:
                withWeekly && reads === 3
                  ? { limit_window_seconds: 604_800, used_percent: 20 }
                  : null,
            },
          });
        }),
      );

      await expect(firstProvider()).resolves.toMatchObject({
        subscriptionUsage: { fiveHour: { remainingPercent: 0 } },
      });
      mockNow(start + 1000);
      await expect(firstSubscription(true)).resolves.toMatchObject({
        subscriptionResetPeriod: "hourly",
        subscriptionUsage: { fiveHour: { remainingPercent: 0, resetAt: null } },
        subscriptionUsageCachedAt: new Date(start).toISOString(),
      });
      mockNow(start + 2000);
      const resetAt = new Date(replacementReset).toISOString();
      const expected = {
        subscriptionResetPeriod: "5-hour window",
        subscriptionNextResetAt: resetAt,
        subscriptionUsage: withWeekly
          ? {
              fiveHour: {
                windowSeconds: 18_000,
                remainingPercent: null,
                resetAt,
              },
              weekly: { remainingPercent: 80 },
            }
          : null,
      };
      await expect(firstSubscription(true)).resolves.toMatchObject(expected);
      if (withWeekly) {
        await expect(firstProvider()).resolves.toMatchObject(expected);
        expect(reads).toBe(3);
        mockNow(replacementReset);
      }
      await expect(firstProvider()).resolves.toMatchObject({
        subscriptionUsage: {
          fiveHour: {
            remainingPercent: 90,
            resetAt: withWeekly ? null : resetAt,
          },
        },
      });
      expect(reads).toBe(4);
    },
  );

  it.each([
    "direct",
    "percentage only",
    "reset only",
    "duration only",
  ] as const)(
    "retires the hourly Codex reset when the primary window becomes five hours (%s)",
    async (intermediate) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      await connectCodexAccount(createBddApi(context).user(), randomUUID());
      const reset = start / 1000 + 60;
      let reads = 0;
      let primary: {
        used_percent?: number;
        limit_window_seconds?: number;
        reset_at?: number;
      } = { used_percent: 100, limit_window_seconds: 3600, reset_at: reset };
      server.use(
        http.get("https://chatgpt.com/backend-api/wham/usage", () => {
          reads += 1;
          return HttpResponse.json({ rate_limit: { primary_window: primary } });
        }),
      );
      await expect(firstProvider()).resolves.toMatchObject({
        subscriptionResetPeriod: "hourly",
        subscriptionNextResetAt: new Date(start + 60_000).toISOString(),
      });
      if (intermediate === "duration only") {
        mockNow(start + 1000);
        primary = { limit_window_seconds: 18_000 };
        await expect(firstSubscription(true)).resolves.toMatchObject({
          subscriptionUsage: null,
          subscriptionUsageCachedAt: null,
          subscriptionResetPeriod: null,
          subscriptionNextResetAt: null,
        });
      } else if (intermediate !== "direct") {
        mockNow(start + 1000);
        primary =
          intermediate === "percentage only"
            ? { used_percent: 100 }
            : { reset_at: reset + 30 };
        const partial = await firstSubscription(true);
        expect(partial?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(0);
      }
      mockNow(start + 2000);
      primary = { used_percent: 10, limit_window_seconds: 18_000 };
      const current = await firstSubscription(intermediate !== "duration only");
      mockNow(start + 3000);
      const cached = await firstProvider();
      for (const result of [current, cached]) {
        expect(result).toMatchObject({
          subscriptionUsage: {
            fiveHour: {
              windowSeconds: 18_000,
              remainingPercent: 90,
              resetAt: null,
            },
          },
          subscriptionResetPeriod: null,
          subscriptionNextResetAt: null,
        });
      }
      mockNow(start + 90_000);
      await expect(firstProvider()).resolves.toStrictEqual(cached);
      expect(reads).toBe(intermediate === "direct" ? 2 : 3);
    },
  );

  it.each(["reset only", "with weekly usage"] as const)(
    "keeps the five-hour Codex summary when only the reset time changes (%s)",
    async (scenario) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      await connectCodexAccount(createBddApi(context).user(), randomUUID());
      const reset = start + 60_000;
      const withWeekly = scenario === "with weekly usage";
      let reads = 0;
      server.use(
        http.get("https://chatgpt.com/backend-api/wham/usage", () => {
          reads += 1;
          if (reads === 2) {
            return HttpResponse.json({
              rate_limit: {
                primary_window: { reset_at: reset / 1000 },
                secondary_window: withWeekly
                  ? { used_percent: 20, limit_window_seconds: 604_800 }
                  : null,
              },
            });
          }
          return HttpResponse.json({
            rate_limit: {
              primary_window: {
                used_percent: reads === 1 ? 30 : 10,
                limit_window_seconds: 18_000,
                reset_at: reset / 1000 + 120,
              },
            },
          });
        }),
      );
      const initial = await firstProvider();
      expect(initial?.subscriptionResetPeriod).toBe("5-hour window");
      mockNow(start + 1000);
      const partial = await firstSubscription(true);
      const summary = {
        subscriptionResetPeriod: "5-hour window",
        subscriptionNextResetAt: new Date(reset).toISOString(),
      };
      expect(partial).toMatchObject({
        ...summary,
        subscriptionUsage: withWeekly
          ? { weekly: { remainingPercent: 80 } }
          : null,
      });
      mockNow(reset - 1);
      await expect(firstProvider()).resolves.toMatchObject({
        ...summary,
        subscriptionUsage: {
          fiveHour: {
            windowSeconds: 18_000,
            resetAt: summary.subscriptionNextResetAt,
            remainingPercent: withWeekly ? null : 70,
          },
        },
      });
      expect(reads).toBe(2);
      mockNow(reset);
      const next = await firstSubscription();
      expect(next?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(90);
      expect(reads).toBe(3);
    },
  );

  it("keeps the live Codex window when the first matching window has elapsed", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const resetAt = new Date(start + 60_000).toISOString();
    const reads = mockCodexRateLimits([
      {
        primary_window: {
          used_percent: 100,
          limit_window_seconds: 18_000,
          reset_at: start / 1000,
        },
        secondary_window: {
          used_percent: 20,
          limit_window_seconds: 18_000,
          reset_at: start / 1000 + 60,
        },
      },
    ]);
    for (const account of [await firstProvider(), await firstSubscription()]) {
      expect(account).toMatchObject({
        subscriptionNextResetAt: resetAt,
        subscriptionUsage: { fiveHour: { remainingPercent: 80, resetAt } },
      });
    }
    expect(reads()).toBe(1);
  });

  it.each(["reset", "duration"] as const)(
    "labels a Codex reset when the %s arrives first",
    async (first) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      await connectCodexAccount(createBddApi(context).user(), randomUUID());
      const duration = { primary_window: { limit_window_seconds: 18_000 } };
      const deadline = { primary_window: { reset_at: start / 1000 + 60 } };
      const reads = mockCodexRateLimits(
        first === "reset" ? [deadline, duration] : [duration, deadline],
      );

      const reset = new Date(start + 60_000).toISOString();
      await expect(firstProvider()).resolves.toMatchObject({
        subscriptionNextResetAt: first === "reset" ? reset : null,
        subscriptionResetPeriod: null,
      });
      mockNow(start + 1000);
      await expect(firstSubscription()).resolves.toMatchObject({
        subscriptionNextResetAt: reset,
        subscriptionResetPeriod: "5-hour window",
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
      });
      expect(reads()).toBe(2);
    },
  );

  it("does not renew an unmeasured duration when weekly quota refreshes", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const reads = mockCodexRateLimits([
      {
        primary_window: { limit_window_seconds: 3600 },
        secondary_window: { used_percent: 10, limit_window_seconds: 604_800 },
      },
      { secondary_window: { used_percent: 20, limit_window_seconds: 604_800 } },
      { primary_window: { used_percent: 25 } },
    ]);
    const initial = await firstProvider();
    expect(initial?.subscriptionUsage).toMatchObject({
      fiveHour: null,
      weekly: { remainingPercent: 90 },
    });
    await expect(firstSubscription()).resolves.toStrictEqual(initial);
    mockNow(start + CACHE_TTL_MS - 1000);
    const refreshed = await firstSubscription(true);
    expect(refreshed?.subscriptionUsage?.weekly?.remainingPercent).toBe(80);
    mockNow(start + CACHE_TTL_MS);
    await expect(firstProvider()).resolves.toStrictEqual(refreshed);
    expect(reads()).toBe(2);
    await expect(firstSubscription(true)).resolves.toMatchObject({
      subscriptionUsage: {
        fiveHour: { remainingPercent: 75, windowSeconds: null },
      },
    });
    expect(reads()).toBe(3);
  });

  it("keeps a reset-only window when a previous cycle arrives late", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const reads = mockCodexRateLimits([
      {
        primary_window: {
          limit_window_seconds: 18_000,
          reset_at: start / 1000 + 60,
        },
      },
      {
        primary_window: {
          limit_window_seconds: 3600,
          reset_at: start / 1000 - 1,
        },
      },
      { primary_window: { used_percent: 100 } },
      { primary_window: { used_percent: 10 } },
    ]);

    const resetAt = new Date(start + 60_000).toISOString();
    const summary = {
      subscriptionNextResetAt: resetAt,
      subscriptionResetPeriod: "5-hour window",
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    };
    await expect(firstProvider()).resolves.toMatchObject(summary);
    mockNow(start + 1000);
    await expect(firstSubscription()).resolves.toMatchObject(summary);
    mockNow(start + 2000);
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: {
        fiveHour: { windowSeconds: 18_000, remainingPercent: 0, resetAt },
      },
    });
    mockNow(start + 60_000);
    await expect(firstSubscription()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 90 } },
    });
    expect(reads()).toBe(4);
  });

  it("keeps exhaustion when a delayed reset predates the amount", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start + 3);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const reads = mockCodexRateLimits([
      {
        primary_window: {
          used_percent: 100,
          limit_window_seconds: 18_000,
          reset_at: start / 1000 + 60,
        },
      },
      { primary_window: { limit_window_seconds: 18_000 } },
      { primary_window: { reset_at: start / 1000 } },
      {
        primary_window: { limit_window_seconds: 3600, reset_at: start / 1000 },
      },
    ]);

    const expected = {
      subscriptionNextResetAt: new Date(start + 60_000).toISOString(),
      subscriptionResetPeriod: "5-hour window",
      subscriptionUsage: { fiveHour: { remainingPercent: 0 } },
      subscriptionUsageCachedAt: new Date(start + 3).toISOString(),
    };
    await expect(firstProvider()).resolves.toMatchObject(expected);
    // A worker five milliseconds behind confirms only the duration.
    mockNow(start - 2);
    await expect(firstSubscription(true)).resolves.toMatchObject(expected);
    mockNow(start + 1000);
    await expect(firstSubscription(true)).resolves.toMatchObject(expected);
    mockNow(start + 2000);
    await expect(firstSubscription(true)).resolves.toMatchObject(expected);
    await expect(firstProvider()).resolves.toMatchObject(expected);
    expect(reads()).toBe(4);
  });

  it("keeps a lagging worker's measurement through delayed resets from the previous cycle", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start + 3);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const reset = start + 60_000;
    const reads = mockCodexRateLimits([
      {
        primary_window: {
          used_percent: 50,
          limit_window_seconds: 18_000,
          reset_at: reset / 1000,
        },
      },
      { primary_window: { used_percent: 100 } },
      {
        primary_window: { limit_window_seconds: 3600, reset_at: start / 1000 },
      },
      { primary_window: { limit_window_seconds: 18_000 } },
      { secondary_window: { used_percent: 20 } },
      { primary_window: { reset_at: start / 1000 } },
      { primary_window: { used_percent: 10 } },
    ]);

    await firstProvider();
    // This measurement follows the first read, even on a slower clock.
    mockNow(start - 2);
    const exhausted = {
      subscriptionNextResetAt: new Date(reset).toISOString(),
      subscriptionResetPeriod: "5-hour window",
      subscriptionUsage: {
        fiveHour: { remainingPercent: 0, windowSeconds: 18_000 },
      },
    };
    await expect(firstSubscription(true)).resolves.toMatchObject(exhausted);
    mockNow(start + 1000);
    await expect(firstSubscription(true)).resolves.toMatchObject(exhausted);
    // Updating the duration and then the weekly quota separates the
    // original amount from both the metadata and the current measurement.
    mockNow(start + 2000);
    await firstSubscription(true);
    mockNow(start + 3000);
    await firstSubscription(true);
    mockNow(start + 4000);
    await expect(firstSubscription(true)).resolves.toMatchObject(exhausted);
    await expect(firstProvider()).resolves.toMatchObject({
      ...exhausted,
      subscriptionUsage: {
        ...exhausted.subscriptionUsage,
        weekly: { remainingPercent: 80 },
      },
    });
    expect(reads()).toBe(6);
    mockNow(reset);
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 90 } },
    });
    expect(reads()).toBe(7);
  });

  it.each([
    { used: 100, nextReset: true },
    { used: 50, nextReset: true },
    { used: 100, nextReset: false },
    { used: 50, nextReset: false },
  ])(
    "expires an older reading without replacing newer window metadata (used=$used, next reset=$nextReset)",
    async ({ used, nextReset }) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      await connectCodexAccount(createBddApi(context).user(), randomUUID());
      const deadline = start + 120_000;
      const resetAt = nextReset ? new Date(deadline).toISOString() : null;
      const reads = mockCodexRateLimits([
        {
          primary_window: { used_percent: used, limit_window_seconds: 18_000 },
        },
        {
          primary_window: {
            limit_window_seconds: 18_000,
            reset_at: nextReset ? deadline / 1000 : null,
          },
        },
        { primary_window: { reset_at: start / 1000 + 30 } },
        { primary_window: { used_percent: 10 } },
      ]);
      const initial = await firstProvider();
      expect(initial?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(
        100 - used,
      );
      mockNow(start + 60_000);
      const updated = await firstSubscription(true);
      expect(updated?.subscriptionNextResetAt).toBe(resetAt);

      // The reset happened after the measurement but before the metadata update.
      mockNow(start + 65_000);
      await expect(firstSubscription(true)).resolves.toMatchObject({
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
        subscriptionNextResetAt: resetAt,
      });
      const current = await firstProvider();
      expect(current?.subscriptionUsage?.fiveHour).toMatchObject({
        remainingPercent: 90,
        windowSeconds: 18_000,
        resetAt,
      });
      await expect(firstSubscription()).resolves.toStrictEqual(current);
      expect(reads()).toBe(4);
    },
  );

  it.each([
    { duration: 18_000, remaining: null },
    { duration: 3600, remaining: 0 },
  ])(
    "checks a delayed reset against the exhausted window when weekly usage refreshes (duration=$duration)",
    async ({ duration, remaining }) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      await connectCodexAccount(createBddApi(context).user(), randomUUID());
      const reads = mockCodexRateLimits([
        {
          primary_window: { used_percent: 100, limit_window_seconds: 18_000 },
        },
        { primary_window: { reset_at: start / 1000 + 120 } },
        {
          primary_window: {
            limit_window_seconds: duration,
            reset_at: start / 1000 + 30,
          },
          secondary_window: { used_percent: 20, limit_window_seconds: 604_800 },
        },
      ]);
      await firstProvider();
      mockNow(start + 60_000);
      await firstSubscription(true);
      mockNow(start + 65_000);
      const current = await firstSubscription(true);
      expect(current?.subscriptionUsage).toMatchObject({
        fiveHour: {
          remainingPercent: remaining,
          windowSeconds: 18_000,
          resetAt: new Date(start + 120_000).toISOString(),
        },
        weekly: { remainingPercent: 80 },
      });
      await expect(firstProvider()).resolves.toStrictEqual(current);
      expect(reads()).toBe(3);
    },
  );

  it("retries after a reset when the provider only updates the other deadline", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    let reads = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        reads += 1;
        if (reads === 2) {
          return HttpResponse.json({
            rate_limit: { secondary_window: { reset_at: start / 1000 + 120 } },
          });
        }
        return HttpResponse.json({
          rate_limit: {
            primary_window:
              reads === 1
                ? { used_percent: 100, reset_at: start / 1000 + 60 }
                : { used_percent: 10 },
            secondary_window: {
              used_percent: 20,
              limit_window_seconds: 604_800,
            },
          },
        });
      }),
    );

    await firstProvider();
    mockNow(start + 60_000);
    const resetAt = new Date(start + 120_000).toISOString();
    await expect(firstSubscription()).resolves.toMatchObject({
      subscriptionNextResetAt: resetAt,
      subscriptionUsage: null,
    });
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: {
        fiveHour: { remainingPercent: 90 },
        weekly: { remainingPercent: 80, resetAt },
      },
    });
    expect(reads).toBe(3);
  });

  it("keeps the weekly Codex summary when a replaced hourly window shared its deadline", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const reset = start / 1000 + 60;
    let reads = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        reads += 1;
        const initial = { used_percent: 100, reset_at: reset };
        return HttpResponse.json({
          rate_limit:
            reads === 1
              ? {
                  primary_window: { ...initial, limit_window_seconds: 3600 },
                  secondary_window: {
                    ...initial,
                    limit_window_seconds: 604_800,
                  },
                }
              : {
                  primary_window: {
                    used_percent: 10,
                    limit_window_seconds: 18_000,
                  },
                },
        });
      }),
    );
    const resetAt = new Date(start + 60_000).toISOString();
    const summary = {
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: resetAt,
    };
    await expect(firstProvider()).resolves.toMatchObject(summary);
    mockNow(start + 1000);
    const expected = {
      ...summary,
      subscriptionUsage: {
        fiveHour: { remainingPercent: 90, resetAt: null },
        weekly: { remainingPercent: 0, resetAt },
      },
    };
    await expect(firstSubscription(true)).resolves.toMatchObject(expected);
    await expect(firstProvider()).resolves.toMatchObject(expected);
    expect(reads).toBe(2);
  });

  it("uses the real reset time when two forced reads start in the same millisecond", async () => {
    const reset = Date.UTC(2030, 0, 1);
    mockNow(reset - 1);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    let reads = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        reads += 1;
        return HttpResponse.json({
          rate_limit: {
            primary_window: {
              used_percent: reads === 2 ? 100 : 20,
              limit_window_seconds: 18_000,
              reset_at: reset / 1000 + (reads > 2 ? 3600 : 0),
            },
          },
        });
      }),
    );

    await expect(firstSubscription(true)).resolves.toMatchObject({
      subscriptionUsageCachedAt: new Date(reset - 1).toISOString(),
    });
    await expect(firstSubscription(true)).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 0 } },
      subscriptionUsageCachedAt: new Date(reset).toISOString(),
    });
    mockNow(reset);
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 80 } },
    });
    expect(reads).toBe(3);
  });

  it("keeps forced timestamps increasing across an ordinary refresh", async () => {
    const reset = Date.UTC(2030, 0, 1);
    mockNow(reset - 1);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const exhausted = {
      primary_window: { used_percent: 100, reset_at: reset / 1000 },
      secondary_window: { used_percent: 100, reset_at: reset / 1000 + 3600 },
    };
    const reads = mockCodexRateLimits([
      exhausted,
      exhausted,
      exhausted,
      { primary_window: { used_percent: 35 } },
      { primary_window: { used_percent: 45 } },
      { primary_window: { used_percent: 10 } },
    ]);
    // Three publications in the same millisecond put the public timestamp
    // one millisecond ahead of the next ordinary read.
    await firstProvider();
    await firstSubscription(true);
    const prior = await firstSubscription(true);
    mockNow(reset);
    const ordinary = await firstProvider();
    expect(ordinary?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(65);
    expect(ordinary?.subscriptionUsageCachedAt).toBe(
      prior?.subscriptionUsageCachedAt,
    );
    const forced = await firstSubscription(true);
    expect(forced).toMatchObject({
      subscriptionUsage: {
        fiveHour: { remainingPercent: 55 },
        weekly: { remainingPercent: 0 },
      },
      subscriptionUsageCachedAt: new Date(reset + 2).toISOString(),
    });
    await expect(firstProvider()).resolves.toStrictEqual(forced);
    expect(reads()).toBe(5);
    mockNow(reset + CACHE_TTL_MS);
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 90 } },
    });
    expect(reads()).toBe(6);
  });

  it("ages quota and credits from the read even when its published timestamp advances", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    let reads = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        reads += 1;
        return HttpResponse.json({
          rate_limit: {
            primary_window: { used_percent: reads === 2 ? 100 : 10 },
          },
          ...(reads === 2 && {
            credits: { has_credits: false, unlimited: false, balance: "0" },
            rate_limit_reset_credits: { available_count: 0 },
          }),
        });
      }),
    );
    await firstProvider();
    const refreshed = {
      subscriptionUsage: { fiveHour: { remainingPercent: 0 } },
      subscriptionUsageCachedAt: new Date(start + 1).toISOString(),
      subscriptionCredits: { balance: 0 },
      subscriptionResetCredits: 0,
    };
    await expect(firstSubscription(true)).resolves.toMatchObject(refreshed);
    mockNow(start + CACHE_TTL_MS - 1);
    await expect(firstProvider()).resolves.toMatchObject(refreshed);
    expect(reads).toBe(2);
    mockNow(start + CACHE_TTL_MS);
    const updated = await firstSubscription();
    expect(updated).toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 90 } },
      subscriptionCredits: null,
    });
    expect(updated?.subscriptionResetCredits).toBeUndefined();
    expect(reads).toBe(3);
  });

  it("keeps the relative reset time and a zero balance when Codex credit details finish later", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    const id = await connectCodexAccount(
      createBddApi(context).user(),
      randomUUID(),
    );
    const usageSent = createDeferredPromise<void>(context.signal);
    const releaseDetails = createDeferredPromise<void>(context.signal);
    let calls = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        calls += 1;
        if (calls === 1) {
          mockNow(start + 1000);
          usageSent.resolve();
        }
        return HttpResponse.json({
          credits: { unlimited: false, balance: "0" },
          rate_limit: {
            primary_window: {
              used_percent: calls === 1 ? 100 : 10,
              limit_window_seconds: 18_000,
              reset_after_seconds: 3,
              reset_at: calls === 1 ? null : start / 1000 + 60,
            },
          },
        });
      }),
      http.get(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        async () => {
          await releaseDetails.promise;
          return HttpResponse.json({ credits: [] });
        },
      ),
    );

    const first = firstSubscription();
    await usageSent.promise;
    const joined = await settleIncludingAbort(
      accept(
        app()(personalSubscriptionsContract).get({ headers, params: { id } }),
        [200],
      ),
    );
    mockNow(start + 2000);
    releaseDetails.resolve();
    const published = await first;
    if (!joined.ok) {
      throw joined.error;
    }
    expect(joined.value.body).toMatchObject({
      id,
      subscriptionCredits: null,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    const resetAt = new Date(start + 4000).toISOString();
    const expected = {
      subscriptionCredits: { balance: 0, unlimited: false },
      subscriptionNextResetAt: resetAt,
      subscriptionUsage: { fiveHour: { remainingPercent: 0, resetAt } },
    };
    expect(published).toMatchObject(expected);
    await expect(firstProvider()).resolves.toMatchObject(expected);
    expect(calls).toBe(1);
    mockNow(start + 4000);
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsageCachedAt: resetAt,
      subscriptionUsage: {
        fiveHour: {
          remainingPercent: 90,
          resetAt: new Date(start + 60_000).toISOString(),
        },
      },
    });
    expect(calls).toBe(2);
  });

  it("cancels a pending Codex usage GET and recovers the abandoned read after expiry", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const entered = createDeferredPromise<AbortSignal>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    let calls = 0;
    server.use(
      http.get(
        "https://chatgpt.com/backend-api/wham/usage",
        async ({ request }) => {
          calls += 1;
          if (calls === 1) {
            entered.resolve(request.signal);
            await release.promise;
          }
          return HttpResponse.json({
            rate_limit: {
              primary_window: {
                used_percent: 25,
                limit_window_seconds: 18_000,
              },
            },
          });
        },
      ),
    );

    const controller = new AbortController();
    const client = setupApp({
      context,
      routes,
      signal: AbortSignal.any([context.signal, controller.signal]),
      rethrowErrors: true,
    })(thirdPartySubscriptionsMainContract);
    const pending = settleIncludingAbort(client.list({ headers }));
    const upstream = await entered.promise;
    const reason = new DOMException("Instance stopped", "AbortError");
    controller.abort(reason);
    release.resolve();
    await expect(pending).resolves.toStrictEqual({ ok: false, error: reason });
    expect(upstream.aborted).toBeTruthy();

    mockNow(start + 31_000);
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 75 } },
      subscriptionUsageCachedAt: new Date(now()).toISOString(),
    });
    expect(calls).toBe(2);
  });

  it("rejects a read that completes after credit consumption even when the cache was empty", async () => {
    const actor = createBddApi(context).user();
    const id = await connectCodexAccount(actor, randomUUID());
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    let calls = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", async () => {
        calls += 1;
        const used = calls === 1 ? 100 : 0;
        if (calls === 1) {
          entered.resolve();
          await release.promise;
        }
        return HttpResponse.json({
          rate_limit: {
            primary_window: {
              used_percent: used,
              limit_window_seconds: 18_000,
            },
          },
        });
      }),
      http.post(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
        () => {
          return HttpResponse.json({ code: "reset" });
        },
      ),
    );
    const read = () => {
      return accept(
        app()(thirdPartySubscriptionsMainContract).list({ headers }),
        [200],
      );
    };
    const pending = read();
    await entered.promise;
    await accept(
      app()(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
        headers,
        params: { id },
        body: { idempotencyKey: randomUUID() },
      }),
      [200],
    );
    release.resolve();
    expect(
      (await pending).body.subscriptions[0]?.subscriptionUsageCachedAt,
    ).toBeNull();
    expect(
      (await read()).body.subscriptions[0]?.subscriptionUsage?.fiveHour
        ?.usedPercent,
    ).toBe(0);
    expect(calls).toBe(2);
  });

  it.each([
    { state: "published", outcome: "response lost" },
    { state: "pending", outcome: "response lost" },
    { state: "published", outcome: "caller cancelled" },
  ] as const)(
    "invalidates a $state usage read during an interrupted Codex reset ($outcome)",
    async ({ state, outcome }) => {
      const id = await connectCodexAccount(
        createBddApi(context).user(),
        randomUUID(),
      );
      const consuming = createDeferredPromise<void>(context.signal);
      const finishReset = createDeferredPromise<void>(context.signal);
      const finishRead = createDeferredPromise<void>(context.signal);
      const controller = new AbortController();
      const cancelled = outcome === "caller cancelled";
      const reason = new DOMException("Instance stopped", "AbortError");
      let reads = 0;
      let attempts = 0;
      server.use(
        http.post(
          "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
          async () => {
            attempts += 1;
            consuming.resolve();
            await finishReset.promise;
            if (cancelled) {
              controller.abort(reason);
              return HttpResponse.json({ code: "reset" });
            }
            return HttpResponse.error();
          },
        ),
        http.get("https://chatgpt.com/backend-api/wham/usage", async () => {
          reads += 1;
          const used = reads === 1 ? 100 : 0;
          if (reads === 1 && state === "pending") {
            finishReset.resolve();
            await finishRead.promise;
          }
          return HttpResponse.json({
            rate_limit: { primary_window: { used_percent: used } },
          });
        }),
      );
      const client = setupApp({
        context,
        routes,
        signal: AbortSignal.any([context.signal, controller.signal]),
        rethrowErrors: cancelled,
      })(personalModelProviderAccountsByIdContract);
      const reset = settleIncludingAbort(
        client.resetSubscriptionUsage({
          headers,
          params: { id },
          body: { idempotencyKey: randomUUID() },
        }),
      );
      await consuming.promise;
      const during = firstProvider();
      if (state === "published") {
        await during;
        finishReset.resolve();
      }
      const response = await reset;
      finishRead.resolve();
      const overlap = await during;
      expect(response).toMatchObject(
        cancelled
          ? { ok: false, error: reason }
          : { ok: true, value: { status: 500 } },
      );
      expect(attempts).toBe(1);
      if (state === "pending") {
        expect(overlap?.subscriptionUsage).toBeNull();
      } else {
        expect(overlap?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(0);
      }
      const current = await firstSubscription();
      expect(current?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(100);
      await expect(firstProvider()).resolves.toStrictEqual(current);
      expect(reads).toBe(2);
    },
  );

  it("refreshes at the earliest reset and preserves a still-exhausted weekly limit during an outage", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    const actor = createBddApi(context).user();
    await connectCodexAccount(actor, randomUUID());
    let calls = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        calls += 1;
        if (calls === 2) {
          return new HttpResponse(null, { status: 503 });
        }
        return HttpResponse.json({
          plan_type: "pro",
          rate_limit: {
            primary_window: {
              used_percent: calls === 1 ? 100 : 0,
              limit_window_seconds: 18_000,
              reset_at: start / 1000 + (calls === 1 ? 60 : 3600),
            },
            secondary_window:
              calls > 3
                ? null
                : {
                    used_percent: 100,
                    limit_window_seconds: 604_800,
                    reset_at: start / 1000 + 86_400,
                  },
          },
        });
      }),
    );
    expect(
      (await firstProvider())?.subscriptionUsage?.fiveHour?.remainingPercent,
    ).toBe(0);
    mockNow(start + 60_000);
    await expect(firstProvider()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: null, weekly: { remainingPercent: 0 } },
      subscriptionUsageCachedAt: new Date(start).toISOString(),
    });
    expect(
      (await firstProvider())?.subscriptionUsage?.fiveHour?.remainingPercent,
    ).toBe(100);
    expect(calls).toBe(3);
    // A missing weekly metric cannot erase the known limit. Its reset is
    // independent of the new five-hour reading's lifetime.
    mockNow(start + 60_000 + CACHE_TTL_MS);
    const partial = {
      subscriptionUsage: {
        fiveHour: { remainingPercent: 100 },
        weekly: {
          remainingPercent: 0,
          resetAt: new Date(start + 86_400_000).toISOString(),
        },
      },
    };
    await expect(firstProvider()).resolves.toMatchObject(partial);
    await expect(firstProvider()).resolves.toMatchObject(partial);
    expect(calls).toBe(4);
  });

  it("keeps the original TTL of a carried zero when publication timestamps coincide", async () => {
    const reset = Date.UTC(2030, 0, 1);
    mockNow(reset - 1);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const initial = {
      primary_window: { used_percent: 100, reset_at: reset / 1000 },
      secondary_window: { used_percent: 100, limit_window_seconds: 604_800 },
    };
    const reads = mockCodexRateLimits([
      initial,
      initial,
      { primary_window: { used_percent: 5 } },
      { secondary_window: { limit_window_seconds: 604_800 } },
      { secondary_window: { used_percent: 25 } },
    ]);
    // A forced publication advances to the next millisecond, when only
    // the primary window will refresh.
    await firstSubscription(true);
    const prior = await firstSubscription(true);
    mockNow(reset);
    const current = await firstProvider();
    expect(current?.subscriptionUsageCachedAt).toBe(
      prior?.subscriptionUsageCachedAt,
    );
    expect(current?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(95);

    mockNow(reset + 500);
    await firstSubscription(true);
    const expiry = reset - 1 + CACHE_TTL_MS;
    mockNow(expiry - 1);
    const before = await firstProvider();
    expect(before?.subscriptionUsage?.weekly?.remainingPercent).toBe(0);
    expect(reads()).toBe(4);
    mockNow(expiry);
    const after = await firstProvider();
    expect(after?.subscriptionUsage?.weekly?.remainingPercent).toBe(75);
    expect(reads()).toBe(5);
  });

  it("refreshes a replaced window when a carried zero shares both timestamps with the new reading", async () => {
    const reset = Date.UTC(2030, 0, 1);
    mockNow(reset - 1);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const reads = mockCodexRateLimits([
      {
        primary_window: { used_percent: 100, reset_at: reset / 1000 },
        secondary_window: { used_percent: 100 },
      },
      {},
      {
        primary_window: {
          used_percent: 5,
          limit_window_seconds: 18_000,
          reset_at: reset / 1000 + 3600,
        },
      },
      { primary_window: { limit_window_seconds: 3600 } },
      { primary_window: { used_percent: 15, limit_window_seconds: 3600 } },
    ]);
    const prior = await firstProvider();
    mockNow(reset + 4);
    await firstProvider();
    // A worker five milliseconds behind retries the miss at the same
    // instant as the first measurement. Only the primary window renews.
    mockNow(reset - 1);
    const current = await firstProvider();
    expect(current?.subscriptionUsageCachedAt).toBe(
      prior?.subscriptionUsageCachedAt,
    );
    expect(current?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(95);
    mockNow(reset + 500);
    await expect(firstSubscription(true)).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: null, weekly: { remainingPercent: 0 } },
    });
    mockNow(reset + 30_000);
    const updated = await firstProvider();
    expect(updated?.subscriptionUsage).toMatchObject({
      fiveHour: { remainingPercent: 85, windowSeconds: 3600 },
      weekly: { remainingPercent: 0 },
    });
    await expect(firstProvider()).resolves.toStrictEqual(updated);
    expect(reads()).toBe(5);
  });

  it("expires only the older exhausted window when neither has a reset time", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    let calls = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        calls += 1;
        if (calls > 2) {
          return new HttpResponse(null, { status: 503 });
        }
        return HttpResponse.json({
          rate_limit: {
            primary_window: {
              used_percent: 100,
              limit_window_seconds: calls === 1 ? 604_800 : 18_000,
            },
          },
        });
      }),
    );
    const exhausted = { remainingPercent: 0, resetAt: null };
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: null, weekly: exhausted },
    });
    const refreshedAt = start + CACHE_TTL_MS - 1000;
    mockNow(refreshedAt);
    const both = {
      subscriptionUsage: { fiveHour: exhausted, weekly: exhausted },
    };
    await expect(firstSubscription(true)).resolves.toMatchObject(both);
    await expect(firstProvider()).resolves.toMatchObject(both);
    expect(calls).toBe(2);
    mockNow(start + CACHE_TTL_MS);
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: exhausted, weekly: null },
      subscriptionUsageCachedAt: new Date(refreshedAt).toISOString(),
    });
    expect(calls).toBe(3);
    mockNow(refreshedAt + CACHE_TTL_MS);
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    expect(calls).toBe(4);
  });

  it.each(["reset", "TTL"] as const)(
    "drops quota and credit details crossing their %s while another account is loading",
    async (boundary) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      const actor = createBddApi(context).user();
      const first = randomUUID();
      const second = randomUUID();
      const id = await connectCodexAccount(actor, first);
      const otherId = await connectCodexAccount(actor, second);
      const deadline = start + (boundary === "reset" ? 1000 : CACHE_TTL_MS);
      const reset =
        boundary === "reset" ? new Date(deadline).toISOString() : null;
      const expiry = reset ?? new Date(start + 3_600_000).toISOString();
      const requests: string[] = [];
      server.use(
        http.get(
          "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
          () => {
            return HttpResponse.json({
              credits: [{ status: "available", expires_at: expiry }],
            });
          },
        ),
        http.get(
          "https://chatgpt.com/backend-api/wham/usage",
          ({ request }) => {
            const account = request.headers.get("chatgpt-account-id") ?? "";
            requests.push(account);
            if (account === second) {
              mockNow(deadline);
            }
            return HttpResponse.json({
              rate_limit_reset_credits: { available_count: 1 },
              rate_limit: {
                primary_window: {
                  used_percent: requests.length === 1 ? 100 : 20,
                  limit_window_seconds: 18_000,
                  reset_after_seconds: boundary === "reset" ? 1 : null,
                },
              },
            });
          },
        ),
      );
      const detail = await accept(
        app()(personalSubscriptionsContract).get({ headers, params: { id } }),
        [200],
      );
      expect(detail.body).toMatchObject({
        subscriptionNextResetAt: reset,
        subscriptionResetCreditsNextExpiresAt: expiry,
        subscriptionUsage: { fiveHour: { remainingPercent: 0 } },
      });
      mockNow(deadline - 1000);
      const list = await accept(
        app()(thirdPartySubscriptionsMainContract).list({ headers }),
        [200],
      );
      const cached = list.body.subscriptions.find((item) => {
        return item.id === id;
      });
      expect(cached).toMatchObject({
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
        subscriptionNextResetAt: null,
        subscriptionResetPeriod: null,
        subscriptionResetCreditsNextExpiresAt: null,
      });
      expect(cached?.subscriptionResetCredits).toBe(
        boundary === "reset" ? 1 : undefined,
      );
      expect(
        list.body.subscriptions.find((item) => {
          return item.id === otherId;
        })?.subscriptionUsage?.fiveHour?.remainingPercent,
      ).toBe(80);
      const next = await accept(
        app()(personalModelProvidersMainContract).list({ headers }),
        [200],
      );
      expect(
        next.body.modelProviders.find((item) => {
          return item.id === id;
        })?.subscriptionUsage?.fiveHour?.remainingPercent,
      ).toBe(80);
      expect(requests).toStrictEqual([first, second, first]);
    },
  );

  it("drops the last elapsed reset from both the quota and the fallback fields during an outage", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    let calls = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        calls += 1;
        if (calls === 2) {
          return new HttpResponse(null, { status: 503 });
        }
        return HttpResponse.json({
          rate_limit: {
            primary_window: {
              used_percent: calls === 1 ? 100 : 10,
              limit_window_seconds: 18_000,
              reset_after_seconds: 60,
            },
          },
        });
      }),
    );
    await expect(firstSubscription()).resolves.toMatchObject({
      subscriptionNextResetAt: new Date(start + 60_000).toISOString(),
      subscriptionUsage: { fiveHour: { remainingPercent: 0 } },
    });
    mockNow(start + 60_000);
    await expect(firstSubscription()).resolves.toMatchObject({
      subscriptionNextResetAt: null,
      subscriptionResetPeriod: null,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    await expect(firstSubscription()).resolves.toMatchObject({
      subscriptionNextResetAt: new Date(start + 120_000).toISOString(),
      subscriptionUsage: { fiveHour: { remainingPercent: 90 } },
    });
    expect(calls).toBe(3);
  });

  it.each(["reconnect", "disconnect"] as const)(
    "discards a Claude read when the same account changes during %s",
    async (action) => {
      const actor = createBddApi(context).user();
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      mockClaudeCodeTokenEndpoint({ accountEmail: actor.email });
      const connect = async () => {
        const result = await accept(
          app()(personalModelProvidersMainContract).upsert({
            headers,
            body: {
              type: "claude-code-oauth-token",
              secret: `sk-ant-oat-${randomUUID()}`,
            },
          }),
          [200, 201],
        );
        return result.body.provider.id;
      };
      const id = await connect();
      const entered = createDeferredPromise<void>(context.signal);
      const release = createDeferredPromise<void>(context.signal);
      let calls = 0;
      server.use(
        http.get("https://api.anthropic.com/api/oauth/usage", async () => {
          calls += 1;
          const utilization = calls === 1 ? 100 : 0;
          if (calls === 1) {
            entered.resolve();
            await release.promise;
          }
          return HttpResponse.json({ five_hour: { utilization } });
        }),
      );
      const pending = accept(
        app()(personalSubscriptionsContract).get({ headers, params: { id } }),
        [200, 404],
      );
      await entered.promise;
      if (action === "disconnect") {
        await accept(
          app()(personalModelProviderAccountsByIdContract).delete({
            headers,
            params: { id },
          }),
          [204],
        );
      } else {
        await expect(connect()).resolves.toBe(id);
      }
      release.resolve();
      const detail = await pending;
      const list = await accept(
        app()(thirdPartySubscriptionsMainContract).list({ headers }),
        [200],
      );
      if (action === "disconnect") {
        expect(detail.status).toBe(404);
        expect(list.body.subscriptions).toHaveLength(0);
        expect(calls).toBe(1);
      } else {
        expect(detail).toMatchObject({
          status: 200,
          body: { id, subscriptionUsageCachedAt: null },
        });
        expect(list.body.subscriptions[0]).toMatchObject({
          id,
          subscriptionUsage: { fiveHour: { usedPercent: 0 } },
        });
        expect(calls).toBe(2);
      }
    },
  );

  it("preserves credit data through partial reads without extending its lifetime and honors a confirmed zero", async () => {
    const start = Date.UTC(2030, 0, 3);
    mockNow(start);
    const actor = createBddApi(context).user();
    await connectCodexAccount(actor, randomUUID());
    const expiry = new Date(start + 3_600_000).toISOString();
    let calls = 0;
    server.use(
      http.get(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        () => {
          return HttpResponse.json({
            credits: [{ status: "available", expires_at: expiry }],
          });
        },
      ),
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        calls += 1;
        const rateLimit = {
          primary_window: { used_percent: 0, limit_window_seconds: 18_000 },
        };
        if (calls === 1) {
          return HttpResponse.json({
            plan_type: "pro",
            rate_limit: rateLimit,
            credits: { has_credits: true, unlimited: false, balance: "50" },
            rate_limit_reset_credits: { available_count: 2 },
          });
        }
        if (calls === 2) {
          return HttpResponse.json({ plan_type: "pro" });
        }
        if (calls === 3) {
          return HttpResponse.json({ rate_limit: rateLimit });
        }
        if (calls === 4) {
          return HttpResponse.json({
            rate_limit: rateLimit,
            credits: { has_credits: true, unlimited: false },
            rate_limit_reset_credits: { available_count: 2 },
          });
        }
        return HttpResponse.json({
          rate_limit: rateLimit,
          credits: { has_credits: false, unlimited: false, balance: "0" },
          rate_limit_reset_credits: { available_count: 0 },
        });
      }),
    );
    const original = {
      planType: "pro",
      subscriptionCredits: { balance: 50 },
      subscriptionResetCredits: 2,
      subscriptionResetCreditsNextExpiresAt: expiry,
    };
    await expect(firstSubscription()).resolves.toMatchObject(original);
    mockNow(start + 60_000);
    await expect(firstSubscription(true)).resolves.toMatchObject({
      ...original,
      subscriptionUsageCachedAt: null,
    });
    await expect(firstSubscription(true)).resolves.toMatchObject({
      ...original,
      subscriptionUsageCachedAt: new Date(start + 60_000).toISOString(),
    });
    await expect(firstSubscription(true)).resolves.toMatchObject({
      ...original,
      subscriptionUsageCachedAt: new Date(start + 60_001).toISOString(),
    });
    mockNow(start + CACHE_TTL_MS);
    await expect(firstSubscription()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 100 } },
      subscriptionUsageCachedAt: new Date(start + 60_001).toISOString(),
      subscriptionCredits: null,
      subscriptionResetCredits: 2,
      subscriptionResetCreditsNextExpiresAt: null,
    });
    expect(calls).toBe(4);
    await expect(firstSubscription(true)).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 100 } },
      subscriptionResetCredits: 0,
      subscriptionResetCreditsNextExpiresAt: null,
      subscriptionCredits: { balance: 0 },
      subscriptionUsageCachedAt: new Date(start + CACHE_TTL_MS).toISOString(),
    });
    expect(calls).toBe(5);
  });

  it.each(["balance", "reset count"] as const)(
    "keeps newly verified quota and a zero %s when the other credit field expires",
    async (field) => {
      const start = Date.UTC(2030, 0, 3);
      mockNow(start);
      await connectCodexAccount(createBddApi(context).user(), randomUUID());
      let reads = 0;
      server.use(
        http.get("https://chatgpt.com/backend-api/wham/usage", () => {
          reads += 1;
          if (reads > 2) {
            return new HttpResponse(null, { status: 503 });
          }
          const first = reads === 1;
          return HttpResponse.json({
            rate_limit: {
              primary_window: {
                used_percent: first ? 20 : 100,
                limit_window_seconds: 18_000,
              },
            },
            credits:
              first || field === "balance"
                ? { unlimited: false, balance: first ? "50" : "0" }
                : undefined,
            rate_limit_reset_credits:
              first || field === "reset count"
                ? { available_count: first ? 2 : 0 }
                : undefined,
          });
        }),
      );
      await expect(firstProvider()).resolves.toMatchObject({
        subscriptionCredits: { balance: 50 },
        subscriptionResetCredits: 2,
      });
      const refreshedAt = start + CACHE_TTL_MS - 1000;
      mockNow(refreshedAt);
      const exhausted = { fiveHour: { remainingPercent: 0 } };
      await expect(firstSubscription(true)).resolves.toMatchObject({
        subscriptionUsage: exhausted,
        subscriptionCredits: { balance: field === "balance" ? 0 : 50 },
        subscriptionResetCredits: field === "reset count" ? 0 : 2,
      });
      mockNow(start + CACHE_TTL_MS);
      const cached = await firstProvider();
      const forced = await firstSubscription(true);
      for (const result of [cached, forced]) {
        expect(result?.subscriptionCredits?.balance).toBe(
          field === "balance" ? 0 : undefined,
        );
        expect(result?.subscriptionResetCredits).toBe(
          field === "reset count" ? 0 : undefined,
        );
        expect(result?.subscriptionUsage).toMatchObject(exhausted);
        expect(result?.subscriptionUsageCachedAt).toBe(
          new Date(refreshedAt).toISOString(),
        );
      }
      expect(reads).toBe(3);
      mockNow(refreshedAt + CACHE_TTL_MS);
      const expired = await firstProvider();
      expect(expired?.subscriptionUsage).toBeNull();
      expect(expired?.subscriptionCredits?.balance).toBeUndefined();
      expect(expired?.subscriptionResetCredits).toBeUndefined();
      expect(reads).toBe(4);
    },
  );

  it("does not renew the lifetime of cached credit details on a forced quota refresh", async () => {
    const start = Date.UTC(2030, 0, 3);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    const expiry = new Date(start + 3_600_000).toISOString();
    let lookups = 0;
    let reads = 0;
    server.use(
      http.get(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        () => {
          lookups += 1;
          if (lookups > 1) {
            return new HttpResponse(null, { status: 503 });
          }
          return HttpResponse.json({
            credits: [{ status: "available", expires_at: expiry }],
          });
        },
      ),
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        reads += 1;
        return HttpResponse.json({
          rate_limit: {
            primary_window: {
              used_percent: reads,
              limit_window_seconds: 18_000,
            },
          },
          rate_limit_reset_credits: { available_count: 2 },
        });
      }),
    );
    await expect(firstSubscription()).resolves.toMatchObject({
      subscriptionResetCreditsNextExpiresAt: expiry,
    });
    mockNow(start + CACHE_TTL_MS - 1000);
    await expect(firstSubscription(true)).resolves.toMatchObject({
      subscriptionResetCreditsNextExpiresAt: expiry,
      subscriptionUsage: { fiveHour: { usedPercent: 2 } },
    });
    expect(lookups).toBe(1);
    mockNow(start + CACHE_TTL_MS);
    const cached = await firstProvider();
    const forced = await firstSubscription(true);
    const countOnly = {
      subscriptionResetCredits: 2,
      subscriptionResetCreditsNextExpiresAt: null,
    };
    expect(cached).toMatchObject({
      ...countOnly,
      subscriptionUsage: { fiveHour: { usedPercent: 2 } },
    });
    expect(forced).toMatchObject({
      ...countOnly,
      subscriptionUsage: { fiveHour: { usedPercent: 3 } },
    });
    expect(lookups).toBe(2);
    expect(reads).toBe(3);
  });

  it("keeps verified credits across an outage before the first quota reading, without caching a miss", async () => {
    const start = Date.UTC(2030, 0, 3);
    mockNow(start);
    await connectCodexAccount(createBddApi(context).user(), randomUUID());
    let calls = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        calls += 1;
        if (calls === 1) {
          return HttpResponse.json({
            plan_type: "plus",
            credits: { unlimited: false, balance: "12" },
            rate_limit_reset_credits: { available_count: 0 },
          });
        }
        if (calls === 2) {
          return new HttpResponse(null, { status: 503 });
        }
        if (calls === 4) {
          return HttpResponse.json({
            rate_limit_reset_credits: { available_count: 1 },
          });
        }
        return HttpResponse.json({
          rate_limit: {
            primary_window: { used_percent: 40, limit_window_seconds: 18_000 },
          },
        });
      }),
    );
    const credits = {
      planType: "plus",
      subscriptionCredits: { balance: 12 },
      subscriptionResetCredits: 0,
    };
    const missing = {
      ...credits,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    };
    await expect(firstProvider()).resolves.toMatchObject(missing);
    mockNow(start + 60_000);
    await expect(firstProvider()).resolves.toMatchObject(missing);
    await expect(firstProvider()).resolves.toMatchObject({
      ...credits,
      subscriptionUsage: { fiveHour: { remainingPercent: 60 } },
      subscriptionUsageCachedAt: new Date(start + 60_000).toISOString(),
    });
    mockNow(start + CACHE_TTL_MS);
    const cached = await firstSubscription();
    expect(cached).toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 60 } },
      subscriptionUsageCachedAt: new Date(start + 60_000).toISOString(),
      subscriptionCredits: null,
    });
    expect(cached?.subscriptionResetCredits).toBeUndefined();
    expect(calls).toBe(3);
    const quotaExpiry = start + 60_000 + CACHE_TTL_MS;
    mockNow(quotaExpiry);
    // A new reset count must not renew the expired balance or quota.
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionCredits: null,
      subscriptionResetCredits: 1,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionCredits: null,
      subscriptionResetCredits: 1,
      subscriptionUsageCachedAt: new Date(quotaExpiry).toISOString(),
    });
    expect(calls).toBe(5);
  });

  it("persists a tier and zero credits independently of usage, and rejects a result after its deadline", async () => {
    const start = Date.UTC(2030, 0, 4);
    mockNow(start);
    const actor = createBddApi(context).user();
    const id = await connectCodexAccount(actor, randomUUID());
    let calls = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        calls += 1;
        if (calls === 2) {
          return HttpResponse.json({
            plan_type: "pro",
            rate_limit_reset_credits: { available_count: 0 },
          });
        }
        if (calls === 3) {
          mockNow(start + 61_000);
        }
        return HttpResponse.json({
          plan_type: "plus",
          rate_limit_reset_credits: { available_count: 2 },
          rate_limit: {
            primary_window: {
              used_percent: calls === 1 ? 100 : 0,
              limit_window_seconds: 18_000,
            },
          },
        });
      }),
    );
    const detail = async () => {
      const response = await accept(
        app()(personalSubscriptionsContract).get({ headers, params: { id } }),
        [200],
      );
      return response.body;
    };
    await expect(firstProvider()).resolves.toMatchObject({
      planType: "plus",
      subscriptionResetCredits: 2,
    });
    mockNow(start + 1000);
    const expected = {
      planType: "pro",
      subscriptionResetCredits: 0,
      subscriptionResetCreditsNextExpiresAt: null,
      subscriptionUsageCachedAt: new Date(start).toISOString(),
      subscriptionUsage: { fiveHour: { remainingPercent: 0 } },
    };
    await expect(detail()).resolves.toMatchObject(expected);
    await expect(firstProvider()).resolves.toMatchObject(expected);
    await expect(detail()).resolves.toMatchObject(expected);
    await expect(firstProvider()).resolves.toMatchObject(expected);
    expect(calls).toBe(3);
  });

  it("does not refresh a Codex token on usage 401 and surfaces reconnect state set by scheduled refresh", async () => {
    mockEnv("CRON_SECRET", "usage-cache-cron-secret");
    const start = Date.UTC(2030, 0, 3, 12, 0, 0);
    mockNow(start);
    const isolated = await setupApp({ context, routes, isolatePg: true });
    const actor = createBddApi(context).user({
      orgId: `org_codex_401_no_refresh_${randomUUID()}`,
    });
    const codexAccountId = `codex-401-${randomUUID()}`;
    const codexRefreshToken = `rt_codex_401_${randomUUID()}`;
    mockCodexDeviceAuthProvider({
      accountId: codexAccountId,
      refreshToken: codexRefreshToken,
      accessTokenExpiresAt: Math.floor(start / 1000) + 3600,
    });
    const authDevice = createAuthDeviceApiActions(context);
    const started = await authDevice.requestCodexStart(
      actor,
      "personal",
      [200],
      { mode: "add" },
    );
    if (started.status !== 200) {
      throw new Error("Expected Codex connection to start");
    }
    const completed = await authDevice.requestCodexComplete(
      actor,
      started.body.sessionToken,
      [200],
    );
    if (!("status" in completed.body) || completed.body.status !== "complete") {
      throw new Error("Expected Codex connection to complete");
    }
    const codexId = completed.body.provider.id;

    const seenAuthHeaders: string[] = [];
    let refreshCount = 0;

    server.use(
      http.post("https://auth.openai.com/oauth/token", async ({ request }) => {
        const body = (await request.json()) as { refresh_token?: unknown };
        if (body.refresh_token === codexRefreshToken) {
          refreshCount += 1;
        }
        return HttpResponse.json(
          {
            error: {
              code: "refresh_token_reused",
              message: "Refresh token already used",
            },
          },
          { status: 401 },
        );
      }),
      http.get("https://chatgpt.com/backend-api/wham/usage", ({ request }) => {
        seenAuthHeaders.push(request.headers.get("authorization") ?? "");
        return HttpResponse.json({ detail: "revoked" }, { status: 401 });
      }),
    );

    // 1. Usage 401 does not trigger an on-demand OpenAI refresh.
    const during401 = await accept(
      isolated(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(refreshCount).toBe(0);
    expect(seenAuthHeaders).toHaveLength(1);
    expect(during401.body.subscriptions[0]).toMatchObject({
      id: codexId,
      needsReconnect: false,
      subscriptionCredits: null,
      subscriptionUsageCachedAt: null,
    });

    // 2. Once the scheduled refresh cron hits a terminal rejection, list() surfaces needsReconnect.
    await accept(
      isolated(cronRefreshCodexTokensContract).refresh({
        headers: { authorization: "Bearer usage-cache-cron-secret" },
      }),
      [200],
    );
    expect(refreshCount).toBe(1);

    mockNow(start + CACHE_TTL_MS);
    const terminal = await accept(
      isolated(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(refreshCount).toBe(1);
    expect(seenAuthHeaders).toHaveLength(1);
    expect(terminal.body.subscriptions[0]).toMatchObject({
      id: codexId,
      needsReconnect: true,
      subscriptionCredits: null,
      lastRefreshErrorCode: "refresh_token_reused",
    });
  });

  it.each(["already elapsed", "elapsed during I/O"] as const)(
    "preserves a persisted weekly reset when a refresh reports only an %s five-hour window",
    async (timing) => {
      const start = Date.UTC(2030, 0, 1, 12, 0, 0);
      mockNow(start);
      createRouteMocks(context).clerk.session(
        `user_preserve_weekly_${randomUUID()}`,
        `org_preserve_weekly_${randomUUID()}`,
      );
      const weeklyReset = start + 86_400_000;
      const weeklyResetIso = new Date(weeklyReset).toISOString();
      let reads = 0;
      server.use(
        http.get("https://chatgpt.com/backend-api/wham/usage", () => {
          reads += 1;
          if (reads === 1) {
            return HttpResponse.json({
              plan_type: "pro",
              rate_limit: {
                secondary_window: {
                  used_percent: 20,
                  limit_window_seconds: 604_800,
                  reset_at: weeklyReset / 1000,
                },
              },
            });
          }
          if (reads === 2) {
            if (timing === "elapsed during I/O") {
              mockNow(start + 2000);
              return HttpResponse.json({
                rate_limit: {
                  primary_window: {
                    limit_window_seconds: 18_000,
                    reset_at: (start + 1500) / 1000,
                  },
                },
              });
            }
            return HttpResponse.json({
              rate_limit: {
                primary_window: {
                  limit_window_seconds: 18_000,
                  reset_at: start / 1000,
                },
              },
            });
          }
          return HttpResponse.json({ error: "unavailable" }, { status: 503 });
        }),
      );

      await accept(
        app()(personalModelProvidersMainContract).upsert({
          headers,
          body: {
            type: "codex-oauth-token",
            authMethod: "auth_json",
            secrets: { CODEX_AUTH_JSON: codexCredentials().raw },
          },
        }),
        [201],
      );

      mockNow(start + 1000);
      const expected = {
        subscriptionResetPeriod: "weekly",
        subscriptionNextResetAt: weeklyResetIso,
      };
      await expect(firstProvider()).resolves.toMatchObject(expected);
      await expect(firstSubscription()).resolves.toMatchObject(expected);
      expect(reads).toBe(3);
    },
  );

  it.each(["duration only", "duration and reset"] as const)(
    "refreshes on the next ordinary read after a measurement-free duration replacement (%s)",
    async (variant) => {
      const start = Date.UTC(2030, 0, 1, 12, 0, 0);
      mockNow(start);
      await connectCodexAccount(createBddApi(context).user(), randomUUID());
      const replacedReset = start + 1_800_000;
      const weeklyReset = start + 86_400_000;
      const reads = mockCodexRateLimits([
        {
          primary_window: {
            used_percent: 40,
            limit_window_seconds: 18_000,
            reset_at: start / 1000 + 3600,
          },
          secondary_window: {
            used_percent: 20,
            limit_window_seconds: 604_800,
            reset_at: weeklyReset / 1000,
          },
        },
        {
          primary_window:
            variant === "duration only"
              ? { limit_window_seconds: 3600 }
              : {
                  limit_window_seconds: 3600,
                  reset_at: replacedReset / 1000,
                },
        },
        {
          primary_window: {
            used_percent: 15,
            limit_window_seconds: 3600,
            reset_at: replacedReset / 1000,
          },
          secondary_window: {
            used_percent: 25,
            limit_window_seconds: 604_800,
            reset_at: weeklyReset / 1000,
          },
        },
      ]);

      await expect(firstProvider()).resolves.toMatchObject({
        subscriptionUsage: {
          fiveHour: { windowSeconds: 18_000, remainingPercent: 60 },
          weekly: { windowSeconds: 604_800, remainingPercent: 80 },
        },
      });
      mockNow(start + 1000);
      await firstSubscription(true);
      mockNow(start + 2000);
      await expect(firstProvider()).resolves.toMatchObject({
        subscriptionUsage: {
          fiveHour: { windowSeconds: 3600, remainingPercent: 85 },
          weekly: { windowSeconds: 604_800, remainingPercent: 75 },
        },
      });
      expect(reads()).toBe(3);
    },
  );
});
