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
import { codexRefreshHandler } from "./helpers/codex-refresh";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { createRouteMocks } from "./helpers/route-test";
import {
  credentials as codexCredentials,
  jwt as codexJwt,
} from "./helpers/codex-reset-credit-expiry";
import { createBddApi } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockClaudeCodeTokenEndpoint,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";

const CACHE_TTL_MS = 5 * 60 * 1000;
const HOUR_MS = 60 * 60 * 1000;
const DAY_MS = 24 * HOUR_MS;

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

  it.each(["cold miss", "failed forced read"] as const)(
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

  it("keeps a joined measurement through later failed refreshes while a sibling loads", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    const actor = createBddApi(context).user();
    const first = randomUUID();
    const id = await connectCodexAccount(actor, first);
    const timestamp = new Date(start).toISOString();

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
  });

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
    const app = setupApp({ context, routes });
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
      codexRefreshHandler([codexRefreshToken], () => {
        refreshCount += 1;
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
      app(thirdPartySubscriptionsMainContract).list({ headers }),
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
      app(cronRefreshCodexTokensContract).refresh({
        headers: { authorization: "Bearer usage-cache-cron-secret" },
      }),
      [200],
    );
    expect(refreshCount).toBe(1);

    mockNow(start + CACHE_TTL_MS);
    const terminal = await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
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

  it("does not extend or resurrect expired Codex credits on plan-only or partial-credit refreshes", async () => {
    const start = Date.UTC(2030, 0, 5, 12, 0, 0);
    mockNow(start);
    const expiry = new Date(start + 3_600_000).toISOString();
    const id = await connectCodexAccount(
      createBddApi(context).user(),
      randomUUID(),
    );
    let usageCalls = 0;
    let detailsStatus = 200;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        usageCalls += 1;
        if (usageCalls === 1) {
          return HttpResponse.json({
            plan_type: "plus",
            credits: { has_credits: true, unlimited: false, balance: "500" },
            rate_limit_reset_credits: { available_count: 2 },
            rate_limit: {
              primary_window: {
                used_percent: 20,
                limit_window_seconds: 18_000,
              },
            },
          });
        }
        if (usageCalls <= 3) {
          return HttpResponse.json({ plan_type: "pro" });
        }
        return HttpResponse.json({
          rate_limit_reset_credits: { available_count: 1 },
        });
      }),
      http.get(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        () => {
          if (detailsStatus !== 200) {
            return new HttpResponse(null, { status: detailsStatus });
          }
          return HttpResponse.json({
            credits: [{ status: "available", expires_at: expiry }],
          });
        },
      ),
    );

    await expect(firstProvider()).resolves.toMatchObject({
      id,
      planType: "plus",
      subscriptionCredits: { balance: 500, unlimited: false },
      subscriptionResetCredits: 2,
      subscriptionResetCreditsNextExpiresAt: expiry,
    });

    // Within 5 minutes, a plan-only refresh keeps still-fresh credit fields.
    mockNow(start + 10_000);
    detailsStatus = 500;
    await expect(firstSubscription(true)).resolves.toMatchObject({
      planType: "pro",
      subscriptionCredits: { balance: 500, unlimited: false },
      subscriptionResetCredits: 2,
      subscriptionResetCreditsNextExpiresAt: expiry,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });

    // Once the original 5-minute TTL elapses, a plan-only refresh cannot
    // extend or resurrect those expired credit fields.
    mockNow(start + CACHE_TTL_MS);
    const expiredPlanOnly = await firstProvider();
    expect(expiredPlanOnly).toMatchObject({
      planType: "pro",
      subscriptionCredits: null,
      subscriptionResetCreditsNextExpiresAt: null,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    expect(expiredPlanOnly?.subscriptionResetCredits).toBeUndefined();

    // A partial credit refresh reporting only reset credits does not resurrect
    // the expired balance from the earlier snapshot.
    mockNow(start + CACHE_TTL_MS + 1000);
    const resetCreditsOnly = await firstProvider();
    expect(resetCreditsOnly).toMatchObject({
      planType: "pro",
      subscriptionCredits: null,
      subscriptionResetCredits: 1,
      subscriptionResetCreditsNextExpiresAt: null,
    });
    expect(usageCalls).toBe(4);
  });

  it("backs off automatic Codex usage reads for 60 minutes after 401 while allowing explicit refresh, 200 recovery, reconnect, and reset-credit cleanup", async () => {
    const start = Date.UTC(2030, 0, 6, 12, 0, 0);
    mockNow(start);
    const userId = `user_codex_401_backoff_${randomUUID()}`;
    const orgId = `org_codex_401_backoff_${randomUUID()}`;
    createRouteMocks(context).clerk.session(userId, orgId);
    const accountId = `codex-backoff-${randomUUID()}`;
    const makeAuthJson = (accessToken: string) => {
      return JSON.stringify({
        tokens: {
          access_token: accessToken,
          refresh_token: `rt_backoff_${randomUUID()}`,
          account_id: accountId,
          id_token: codexJwt({
            email: "backoff@example.test",
            "https://api.openai.com/auth": {
              chatgpt_account_id: accountId,
              chatgpt_plan_type: "pro",
            },
          }),
        },
      });
    };
    const initialToken = codexJwt({
      exp: Math.floor((start + 7 * DAY_MS) / 1000),
      jti: "at_backoff_1",
    });

    let usageCalls = 0;
    let refreshCalls = 0;
    let mode: "quota" | "401" | "metadata_only" | "503" = "quota";
    let usedPercent = 10;

    server.use(
      http.post("https://auth.openai.com/oauth/token", () => {
        refreshCalls += 1;
        return HttpResponse.json({ error: "unexpected" }, { status: 500 });
      }),
      http.post(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
        () => {
          return HttpResponse.json({ code: "reset", windows_reset: 1 });
        },
      ),
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        usageCalls += 1;
        if (mode === "401") {
          return HttpResponse.json({ detail: "unauthorized" }, { status: 401 });
        }
        if (mode === "503") {
          return HttpResponse.json({ detail: "unavailable" }, { status: 503 });
        }
        if (mode === "metadata_only") {
          return HttpResponse.json({
            plan_type: "pro",
            rate_limit_reset_credits: { available_count: 1 },
          });
        }
        return HttpResponse.json({
          plan_type: "pro",
          rate_limit: {
            primary_window: {
              used_percent: usedPercent,
              limit_window_seconds: 18_000,
              reset_at: Math.floor((now() + 3 * HOUR_MS) / 1000),
            },
          },
        });
      }),
    );

    const created = await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: { CODEX_AUTH_JSON: makeAuthJson(initialToken) },
        },
      }),
      [201],
    );
    const providerId = created.body.provider.id;
    // Populate initial cached quota, then let the 5-minute TTL expire.
    await expect(firstProvider()).resolves.toMatchObject({
      id: providerId,
      subscriptionUsage: { fiveHour: { usedPercent: 10 } },
    });
    const baselineCalls = usageCalls;

    // 1. Automatic 401 applies a 60-minute cooldown across both list routes without calling /oauth/token.
    mockNow(start + CACHE_TTL_MS);
    mode = "401";
    const rejected = await firstProvider();
    expect(rejected).toMatchObject({
      id: providerId,
      needsReconnect: false,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    expect(usageCalls).toBe(baselineCalls + 1);
    expect(refreshCalls).toBe(0);

    await firstSubscription();
    mockNow(start + CACHE_TTL_MS + 59 * 60 * 1000);
    await firstProvider();
    expect(usageCalls).toBe(baselineCalls + 1);

    // 2. Explicit refresh=true and single-account detail probes still hit upstream and extend the 60-minute backoff on another 401.
    await firstSubscription(true);
    expect(usageCalls).toBe(baselineCalls + 2);
    mockNow(start + CACHE_TTL_MS + 61 * 60 * 1000);
    await firstProvider();
    expect(usageCalls).toBe(baselineCalls + 2);

    mockNow(start + CACHE_TTL_MS + 62 * 60 * 1000);
    const detailProbe = await accept(
      app()(personalSubscriptionsContract).get({
        headers,
        params: { id: providerId },
      }),
      [200],
    );
    expect(detailProbe.body).toMatchObject({
      id: providerId,
      needsReconnect: false,
      subscriptionUsage: null,
    });
    expect(usageCalls).toBe(baselineCalls + 3);
    mockNow(start + CACHE_TTL_MS + 120 * 60 * 1000);
    await firstProvider();
    expect(usageCalls).toBe(baselineCalls + 3);

    // 3. Any 200 response (including metadata-only) clears the 401 backoff immediately.
    mode = "metadata_only";
    await expect(firstSubscription(true)).resolves.toMatchObject({
      id: providerId,
      subscriptionResetCredits: 1,
    });
    expect(usageCalls).toBe(baselineCalls + 4);

    mode = "quota";
    usedPercent = 35;
    await expect(firstProvider()).resolves.toMatchObject({
      id: providerId,
      subscriptionUsage: { fiveHour: { usedPercent: 35 } },
    });
    expect(usageCalls).toBe(baselineCalls + 5);

    // 4. Reconnect clears an active 401 backoff immediately.
    mockNow(start + 3 * HOUR_MS);
    mode = "401";
    await firstProvider();
    expect(usageCalls).toBe(baselineCalls + 6);
    await firstProvider();
    expect(usageCalls).toBe(baselineCalls + 6);

    mode = "quota";
    usedPercent = 45;
    const reconnectedToken = codexJwt({
      exp: Math.floor((now() + 7 * DAY_MS) / 1000),
      jti: "at_backoff_reconnected",
    });
    await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: { CODEX_AUTH_JSON: makeAuthJson(reconnectedToken) },
        },
      }),
      [200],
    );
    const afterReconnectCalls = usageCalls;
    await expect(firstProvider()).resolves.toMatchObject({
      id: providerId,
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
    });
    expect(usageCalls).toBe(afterReconnectCalls + 1);

    // 5. Reset-credit consumption clears an active 401 backoff immediately.
    mockNow(start + 4 * HOUR_MS);
    mode = "401";
    await firstProvider();
    const afterSecond401Calls = usageCalls;
    await firstProvider();
    expect(usageCalls).toBe(afterSecond401Calls);

    mode = "quota";
    usedPercent = 12;
    await accept(
      app()(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
        headers,
        params: { id: providerId },
        body: { idempotencyKey: randomUUID() },
      }),
      [200],
    );
    await expect(firstProvider()).resolves.toMatchObject({
      id: providerId,
      subscriptionUsage: { fiveHour: { usedPercent: 12 } },
    });
    expect(usageCalls).toBe(afterSecond401Calls + 1);

    // 6. Upstream 503 does not trigger the 401 backoff cooldown.
    mockNow(start + 5 * HOUR_MS);
    mode = "503";
    await firstProvider();
    const after503Calls = usageCalls;
    mode = "quota";
    usedPercent = 22;
    await expect(firstProvider()).resolves.toMatchObject({
      id: providerId,
      subscriptionUsage: { fiveHour: { usedPercent: 22 } },
    });
    expect(usageCalls).toBe(after503Calls + 1);
    expect(refreshCalls).toBe(0);
  });

  it("seeds Codex 401 backoff and early-refresh handoff when connect-time usage returns 401", async () => {
    mockEnv("CRON_SECRET", "usage-cache-cron-secret");
    const start = Date.UTC(2030, 0, 7, 12, 0, 0);
    mockNow(start);
    const app = setupApp({ context, routes });
    createRouteMocks(context).clerk.session(
      `user_codex_connect_401_${randomUUID()}`,
      `org_codex_connect_401_${randomUUID()}`,
    );

    const accountId = `codex-connect-401-${randomUUID()}`;
    const refreshToken = `rt_connect_401_${randomUUID()}`;
    const revokedAccessToken = codexJwt({
      exp: Math.floor((start + 7 * DAY_MS) / 1000),
      jti: "at_connect_401",
    });
    const rotatedAccessToken = codexJwt({
      exp: Math.floor((start + 10 * DAY_MS) / 1000),
      jti: "at_connect_401_rotated",
    });
    const seenUsageTokens: string[] = [];
    let refreshCalls = 0;

    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", ({ request }) => {
        const auth = request.headers.get("authorization") ?? "";
        seenUsageTokens.push(auth);
        if (auth === `Bearer ${rotatedAccessToken}`) {
          return HttpResponse.json({
            plan_type: "pro",
            rate_limit: {
              primary_window: {
                used_percent: 18,
                limit_window_seconds: 18_000,
                reset_at: Math.floor((now() + 3 * HOUR_MS) / 1000),
              },
            },
          });
        }
        return HttpResponse.json({ detail: "revoked" }, { status: 401 });
      }),
      codexRefreshHandler([refreshToken], () => {
        refreshCalls += 1;
        return HttpResponse.json({
          access_token: rotatedAccessToken,
          refresh_token: `rt_connect_401_next_${randomUUID()}`,
        });
      }),
    );

    const created = await accept(
      app(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: JSON.stringify({
              tokens: {
                access_token: revokedAccessToken,
                refresh_token: refreshToken,
                account_id: accountId,
                id_token: codexJwt({
                  email: "connect-401@example.test",
                  "https://api.openai.com/auth": {
                    chatgpt_account_id: accountId,
                    chatgpt_plan_type: "pro",
                  },
                }),
              },
            }),
          },
        },
      }),
      [201],
    );
    expect(created.body.provider).toMatchObject({ needsReconnect: false });
    expect(seenUsageTokens).toStrictEqual([`Bearer ${revokedAccessToken}`]);

    // Immediate automatic list read stays backed off after connect-time 401.
    const immediatelyListed = await accept(
      app(personalModelProvidersMainContract).list({ headers }),
      [200],
    );
    expect(immediatelyListed.body.modelProviders[0]).toMatchObject({
      id: created.body.provider.id,
      needsReconnect: false,
      subscriptionUsage: null,
    });
    expect(seenUsageTokens).toHaveLength(1);
    expect(refreshCalls).toBe(0);

    // Hourly cron reconciles the early-invalidated token even though exp is 7 days away.
    await accept(
      app(cronRefreshCodexTokensContract).refresh({
        headers: { authorization: "Bearer usage-cache-cron-secret" },
      }),
      [200],
    );

    expect(refreshCalls).toBe(1);

    // Cron cleared the 401 backoff immediately so the next automatic list read recovers.
    const recovered = await accept(
      app(personalModelProvidersMainContract).list({ headers }),
      [200],
    );
    expect(recovered.body.modelProviders[0]).toMatchObject({
      id: created.body.provider.id,
      needsReconnect: false,
      subscriptionUsage: { fiveHour: { usedPercent: 18 } },
    });
    expect(seenUsageTokens).toStrictEqual([
      `Bearer ${revokedAccessToken}`,
      `Bearer ${rotatedAccessToken}`,
    ]);
  });

  it("discards a stale in-flight Codex usage 401 when scheduled refresh rotates the token before commit", async () => {
    mockEnv("CRON_SECRET", "usage-cache-cron-secret");
    const start = Date.UTC(2030, 0, 8, 12, 0, 0);
    mockNow(start);
    const app = setupApp({ context, routes });
    createRouteMocks(context).clerk.session(
      `user_codex_stale_401_${randomUUID()}`,
      `org_codex_stale_401_${randomUUID()}`,
    );

    const accountId = `codex-stale-401-${randomUUID()}`;
    const refreshToken = `rt_stale_401_${randomUUID()}`;
    const oldAccessToken = codexJwt({
      exp: Math.floor((start + 7 * DAY_MS) / 1000),
      jti: "at_stale_old",
    });
    const newAccessToken = codexJwt({
      exp: Math.floor((start + 10 * DAY_MS) / 1000),
      jti: "at_stale_new",
    });
    const rotatedRefreshToken = `rt_stale_401_next_${randomUUID()}`;
    const refreshCalls: string[] = [];
    const staleStarted = createDeferredPromise<void>(context.signal);
    const releaseStale = createDeferredPromise<void>(context.signal);
    let blockNextOldRead = false;
    const seenUsageTokens: string[] = [];

    server.use(
      http.get(
        "https://chatgpt.com/backend-api/wham/usage",
        async ({ request }) => {
          const auth = request.headers.get("authorization") ?? "";
          seenUsageTokens.push(auth);
          if (auth === `Bearer ${newAccessToken}`) {
            return HttpResponse.json({
              plan_type: "pro",
              rate_limit: {
                primary_window: {
                  used_percent: 27,
                  limit_window_seconds: 18_000,
                  reset_at: Math.floor((now() + 3 * HOUR_MS) / 1000),
                },
              },
            });
          }
          if (blockNextOldRead) {
            blockNextOldRead = false;
            staleStarted.resolve();
            await releaseStale.promise;
          }
          return HttpResponse.json({ detail: "revoked" }, { status: 401 });
        },
      ),
      codexRefreshHandler([refreshToken, rotatedRefreshToken], (token) => {
        refreshCalls.push(token);
        if (token !== refreshToken) {
          return HttpResponse.json({ error: "unexpected" }, { status: 503 });
        }
        return HttpResponse.json({
          access_token: newAccessToken,
          refresh_token: rotatedRefreshToken,
        });
      }),
    );

    await accept(
      app(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: JSON.stringify({
              tokens: {
                access_token: oldAccessToken,
                refresh_token: refreshToken,
                account_id: accountId,
                id_token: codexJwt({
                  email: "stale-401@example.test",
                  "https://api.openai.com/auth": {
                    chatgpt_account_id: accountId,
                    chatgpt_plan_type: "pro",
                  },
                }),
              },
            }),
          },
        },
      }),
      [201],
    );

    // Start a forced read using the old token and pause it before it returns 401.
    blockNextOldRead = true;
    const inFlightRead = accept(
      app(thirdPartySubscriptionsMainContract).list({
        headers,
        query: { refresh: "true" },
      }),
      [200],
    );
    await staleStarted.promise;

    // Cron rotates credentials and strips pendingRead while the stale read is in flight.
    await accept(
      app(cronRefreshCodexTokensContract).refresh({
        headers: { authorization: "Bearer usage-cache-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toStrictEqual([refreshToken]);

    // Now let the stale read complete with 401; its revoked claim must not poison cache or tokenExpiresAt.
    releaseStale.resolve();
    await inFlightRead;

    // Next cron run stays a no-op: the stale 401 did not overwrite the rotated 10-day tokenExpiresAt.
    await accept(
      app(cronRefreshCodexTokensContract).refresh({
        headers: { authorization: "Bearer usage-cache-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toStrictEqual([refreshToken]);

    // An immediate automatic list read (without advancing 60 minutes) must use the new token.
    const fresh = await accept(
      app(personalModelProvidersMainContract).list({ headers }),
      [200],
    );
    expect(fresh.body.modelProviders[0]).toMatchObject({
      needsReconnect: false,
      subscriptionUsage: { fiveHour: { usedPercent: 27 } },
    });
    expect(seenUsageTokens.at(-1)).toBe(`Bearer ${newAccessToken}`);
  });

  it("parses, caches, expires, and omits Claude model-scoped weekly windows from limits[]", async () => {
    const start = Date.UTC(2030, 0, 1, 12, 0, 0);
    mockNow(start);
    const fiveHourReset = new Date(start + 5 * HOUR_MS).toISOString();
    const weeklyReset = new Date(start + 7 * DAY_MS).toISOString();
    const fableReset = new Date(start + 2 * 60 * 1000).toISOString();
    const expiredReset = new Date(start - 1000).toISOString();

    const actor = createBddApi(context).user({
      orgId: `org_claude_model_windows_${randomUUID()}`,
    });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    mockClaudeCodeTokenEndpoint({
      accountEmail: actor.email,
      organizationName: `Workspace ${randomUUID()}`,
    });

    let includeModelWindows = true;
    let claudeUsageCalls = 0;
    server.use(
      http.get("https://api.anthropic.com/api/oauth/usage", () => {
        claudeUsageCalls += 1;
        return HttpResponse.json({
          five_hour: { utilization: 8, resets_at: fiveHourReset },
          seven_day: { utilization: 36, resets_at: weeklyReset },
          limits: includeModelWindows
            ? [
                {
                  kind: "session",
                  group: "session",
                  percent: 8,
                  resets_at: fiveHourReset,
                  is_active: true,
                },
                {
                  kind: "weekly_all",
                  group: "weekly",
                  percent: 36,
                  resets_at: weeklyReset,
                  is_active: true,
                },
                {
                  kind: "extra_usage",
                  scope: "organization",
                  percent: "n/a",
                  resets_at: 1_900_000_000,
                },
                {
                  kind: "weekly_scoped",
                  group: "weekly",
                  percent: null,
                  is_active: false,
                  resets_at: fableReset,
                  scope: { model: { id: null, display_name: "Fable" } },
                },
                {
                  kind: "weekly_scoped",
                  group: "weekly",
                  percent: 65,
                  is_active: false,
                  resets_at: fableReset,
                  scope: { model: { id: null, display_name: "Fable" } },
                },
                {
                  kind: "weekly_scoped",
                  group: "weekly",
                  percent: 90,
                  is_active: false,
                  resets_at: fableReset,
                  scope: { model: { id: null, display_name: "Fable" } },
                },
                {
                  kind: "weekly_scoped",
                  group: "weekly",
                  percent: 50,
                  is_active: true,
                  resets_at: expiredReset,
                  scope: {
                    model: { id: "expired-model", display_name: "Old" },
                  },
                },
              ]
            : [],
        });
      }),
    );

    await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: `sk-ant-oat-${randomUUID()}`,
        },
      }),
      [201],
    );

    // 1. Live read skips unrecognized heterogeneous limits[] entries, parses
    //    Fable even when `is_active: false` and `scope.model.id: null`, prefers
    //    measured over reset-only duplicates, and drops expired weekly_scoped rows.
    const first = await firstSubscription();
    expect(claudeUsageCalls).toBe(1);
    expect(first?.subscriptionUsage).toStrictEqual({
      fiveHour: {
        usedPercent: 8,
        remainingPercent: 92,
        resetAt: fiveHourReset,
        windowSeconds: 18_000,
      },
      weekly: {
        usedPercent: 36,
        remainingPercent: 64,
        resetAt: weeklyReset,
        windowSeconds: 604_800,
      },
      modelWindows: [
        {
          key: "fable",
          label: "Fable",
          usedPercent: 65,
          remainingPercent: 35,
          resetAt: fableReset,
          windowSeconds: 604_800,
        },
      ],
    });

    // 2. Within TTL and before Fable resets, cache serves modelWindows without refetching.
    mockNow(start + 60 * 1000);
    const cached = await firstSubscription();
    expect(claudeUsageCalls).toBe(1);
    expect(cached?.subscriptionUsage?.modelWindows).toStrictEqual(
      first?.subscriptionUsage?.modelWindows,
    );

    // 3. Once Fable's reset passes (even within 5-minute TTL), cache refreshes and
    //    omits `modelWindows` when upstream returns none.
    includeModelWindows = false;
    mockNow(Date.parse(fableReset) + 1);
    const refreshed = await firstSubscription();
    expect(claudeUsageCalls).toBe(2);
    expect(refreshed?.subscriptionUsage).toStrictEqual({
      fiveHour: {
        usedPercent: 8,
        remainingPercent: 92,
        resetAt: fiveHourReset,
        windowSeconds: 18_000,
      },
      weekly: {
        usedPercent: 36,
        remainingPercent: 64,
        resetAt: weeklyReset,
        windowSeconds: 604_800,
      },
    });
    expect(refreshed?.subscriptionUsage).not.toHaveProperty("modelWindows");
  });

  it("falls back to limits[] session/weekly_all and carries exhausted modelWindows until reset", async () => {
    const start = Date.UTC(2030, 0, 1, 12, 0, 0);
    mockNow(start);
    const fiveHourReset = new Date(start + 5 * HOUR_MS).toISOString();
    const weeklyReset = new Date(start + 7 * DAY_MS).toISOString();
    const fableReset = new Date(start + 2 * HOUR_MS).toISOString();
    const expiredReset = new Date(start - 1000).toISOString();

    const actor = createBddApi(context).user({
      orgId: `org_claude_model_carry_${randomUUID()}`,
    });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    mockClaudeCodeTokenEndpoint({
      accountEmail: actor.email,
      organizationName: `Workspace ${randomUUID()}`,
    });

    let reads = 0;
    server.use(
      http.get("https://api.anthropic.com/api/oauth/usage", () => {
        reads += 1;
        if (reads === 1) {
          return HttpResponse.json({
            limits: [
              {
                kind: "session",
                scope: "account",
                percent: 12,
                resets_at: fiveHourReset,
                is_active: true,
              },
              {
                kind: "weekly_all",
                scope: "organization",
                percent: 40,
                resets_at: weeklyReset,
                is_active: true,
              },
              {
                kind: "weekly_scoped",
                percent: 50,
                is_active: true,
                resets_at: expiredReset,
                scope: {
                  model: {
                    id: "claude-fable",
                    display_name: "Fable Expired",
                  },
                },
              },
              {
                kind: "weekly_scoped",
                percent: null,
                is_active: false,
                resets_at: fableReset,
                scope: {
                  model: {
                    id: "claude-fable",
                    display_name: "Fable Legacy",
                  },
                },
              },
              {
                kind: "weekly_scoped",
                percent: 100,
                is_active: false,
                resets_at: fableReset,
                scope: { model: { id: "claude-fable", display_name: "Fable" } },
              },
            ],
          });
        }
        return HttpResponse.json({
          five_hour: { utilization: 15, resets_at: fiveHourReset },
          seven_day: { utilization: 42, resets_at: weeklyReset },
          limits: [],
        });
      }),
    );

    await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: `sk-ant-oat-${randomUUID()}`,
        },
      }),
      [201],
    );

    const first = await firstSubscription();
    expect(first?.subscriptionUsage).toStrictEqual({
      fiveHour: {
        usedPercent: 12,
        remainingPercent: 88,
        resetAt: fiveHourReset,
        windowSeconds: 18_000,
      },
      weekly: {
        usedPercent: 40,
        remainingPercent: 60,
        resetAt: weeklyReset,
        windowSeconds: 604_800,
      },
      modelWindows: [
        {
          key: "claude-fable",
          label: "Fable",
          usedPercent: 100,
          remainingPercent: 0,
          resetAt: fableReset,
          windowSeconds: 604_800,
        },
      ],
    });

    // Forced refresh before reset with partial empty limits[] preserves exhausted Fable.
    mockNow(start + 1000);
    const carried = await firstSubscription(true);
    expect(carried?.subscriptionUsage).toMatchObject({
      fiveHour: { remainingPercent: 85 },
      weekly: { remainingPercent: 58 },
      modelWindows: [
        {
          key: "claude-fable",
          label: "Fable",
          usedPercent: 100,
          remainingPercent: 0,
          resetAt: fableReset,
        },
      ],
    });

    // Once reset time passes, carried exhausted Fable expires cleanly.
    mockNow(Date.parse(fableReset) + 1);
    const expired = await firstSubscription();
    expect(reads).toBe(3);
    expect(expired?.subscriptionUsage).not.toHaveProperty("modelWindows");
  });

  it("sends shipped CLI headers on Codex usage and reset-credit requests and backs off on 429 without clearing tokenExpiresAt", async () => {
    mockEnv("CRON_SECRET", "usage-cache-cron-secret");
    const start = Date.UTC(2030, 0, 8, 12, 0, 0);
    mockNow(start);
    const userId = `user_codex_429_backoff_${randomUUID()}`;
    const orgId = `org_codex_429_backoff_${randomUUID()}`;
    createRouteMocks(context).clerk.session(userId, orgId);
    const accountId = `codex-429-${randomUUID()}`;
    const accessToken = codexJwt({
      exp: Math.floor((start + 7 * DAY_MS) / 1000),
      jti: `at_codex_429_${randomUUID()}`,
    });
    const refreshToken = `rt_codex_429_${randomUUID()}`;
    const expectedUserAgent =
      "codex_cli_rs/0.179.0 (Ubuntu 24.4.0; x86_64) unknown (codex_cli_rs; 0.179.0)";

    const usageHeaders: Headers[] = [];
    const resetCreditHeaders: Headers[] = [];
    const consumeHeaders: Headers[] = [];
    let refreshCalls = 0;
    let usageResponse:
      | { readonly kind: "ok"; readonly usedPercent: number }
      | { readonly kind: "429"; readonly retryAfter?: string } = {
      kind: "429",
      retryAfter: "180",
    };

    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", ({ request }) => {
        usageHeaders.push(request.headers);
        if (usageResponse.kind === "429") {
          return HttpResponse.json(
            { detail: "rate_limited" },
            {
              status: 429,
              headers:
                usageResponse.retryAfter !== undefined
                  ? { "retry-after": usageResponse.retryAfter }
                  : undefined,
            },
          );
        }
        return HttpResponse.json({
          plan_type: "pro",
          rate_limit: {
            primary_window: {
              used_percent: usageResponse.usedPercent,
              limit_window_seconds: 18_000,
              reset_at: Math.floor((now() + 3 * HOUR_MS) / 1000),
            },
          },
          rate_limit_reset_credits: { available_count: 1 },
        });
      }),
      http.get(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        ({ request }) => {
          resetCreditHeaders.push(request.headers);
          return HttpResponse.json({
            credits: [
              {
                status: "available",
                expires_at: new Date(now() + 2 * DAY_MS).toISOString(),
              },
            ],
          });
        },
      ),
      http.post(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
        ({ request }) => {
          consumeHeaders.push(request.headers);
          return HttpResponse.json({ code: "reset", windows_reset: 1 });
        },
      ),
      codexRefreshHandler([refreshToken], () => {
        refreshCalls += 1;
        return HttpResponse.json({ error: "unexpected" }, { status: 500 });
      }),
    );

    // 1. Connect-time 429 with Retry-After: 180 seeds 180s backoff without clearing tokenExpiresAt.
    const created = await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: JSON.stringify({
              tokens: {
                access_token: accessToken,
                refresh_token: refreshToken,
                account_id: accountId,
                id_token: codexJwt({
                  email: "codex-429@example.test",
                  "https://api.openai.com/auth": {
                    chatgpt_account_id: accountId,
                    chatgpt_plan_type: "pro",
                  },
                }),
              },
            }),
          },
        },
      }),
      [201],
    );
    const providerId = created.body.provider.id;
    expect(usageHeaders).toHaveLength(1);

    await accept(
      app()(cronRefreshCodexTokensContract).refresh({
        headers: { authorization: "Bearer usage-cache-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toBe(0);

    mockNow(start + 179_000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(1);

    // At the 180s deadline, automatic read retries and succeeds.
    usageResponse = { kind: "ok", usedPercent: 18 };
    mockNow(start + 180_000);
    await expect(firstProvider()).resolves.toMatchObject({
      id: providerId,
      subscriptionUsage: { fiveHour: { usedPercent: 18 } },
      subscriptionResetCredits: 1,
    });
    expect(usageHeaders).toHaveLength(2);
    expect(resetCreditHeaders).toHaveLength(2);

    // Consume a reset credit to exercise and verify the consume endpoint headers.
    await accept(
      app()(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
        headers,
        params: { id: providerId },
        body: { idempotencyKey: randomUUID() },
      }),
      [200],
    );
    expect(consumeHeaders).toHaveLength(1);

    for (const captured of [
      ...usageHeaders,
      ...resetCreditHeaders,
      ...consumeHeaders,
    ]) {
      expect(captured.get("user-agent")).toBe(expectedUserAgent);
      expect(captured.get("accept")).toBe("*/*");
      expect(captured.get("originator")).toBeNull();
      expect(captured.get("chatgpt-account-id")).toBe(accountId);
      expect(captured.get("authorization")).toBe(`Bearer ${accessToken}`);
    }
    expect(consumeHeaders[0]?.get("content-type")).toBe("application/json");

    // 2. Missing Retry-After falls back to the 60s floor.
    const tMissing = start + 180_000 + CACHE_TTL_MS;
    mockNow(tMissing);
    usageResponse = { kind: "429" };
    await firstProvider();
    const afterMissing = usageHeaders.length;
    mockNow(tMissing + 59_000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(afterMissing);

    // 3. Short Retry-After: 5 clamps up to the 60s floor.
    const tShort = tMissing + 60_000;
    mockNow(tShort);
    usageResponse = { kind: "429", retryAfter: "5" };
    await firstProvider();
    const afterShort = usageHeaders.length;
    expect(afterShort).toBe(afterMissing + 1);
    mockNow(tShort + 59_000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(afterShort);

    // 4. HTTP-date Retry-After 300s ahead is honored.
    const tDate = tShort + 60_000;
    mockNow(tDate);
    usageResponse = {
      kind: "429",
      retryAfter: new Date(tDate + 300_000).toUTCString(),
    };
    await firstProvider();
    const afterDate = usageHeaders.length;
    expect(afterDate).toBe(afterShort + 1);
    mockNow(tDate + 299_000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(afterDate);

    // 5. Huge Retry-After: 7200 clamps down to the 60-minute cap, and forceRefresh bypasses it.
    const tCap = tDate + 300_000;
    mockNow(tCap);
    usageResponse = { kind: "429", retryAfter: "7200" };
    await firstProvider();
    const afterCap = usageHeaders.length;
    expect(afterCap).toBe(afterDate + 1);
    mockNow(tCap + HOUR_MS - 1000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(afterCap);

    // Scheduled cron refresh still does not see tokenExpiresAt cleared by 429s.
    await accept(
      app()(cronRefreshCodexTokensContract).refresh({
        headers: { authorization: "Bearer usage-cache-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toBe(0);

    // Automatic retry happens at the 60-minute cap.
    mockNow(tCap + HOUR_MS);
    usageResponse = { kind: "429", retryAfter: "7200" };
    await firstProvider();
    const afterCapRetry = usageHeaders.length;
    expect(afterCapRetry).toBe(afterCap + 1);

    // Explicit forceRefresh bypasses active 429 cooldown and clears it on 200.
    mockNow(tCap + HOUR_MS + 10_000);
    usageResponse = { kind: "ok", usedPercent: 44 };
    await expect(firstSubscription(true)).resolves.toMatchObject({
      id: providerId,
      subscriptionUsage: { fiveHour: { usedPercent: 44 } },
    });
    expect(usageHeaders).toHaveLength(afterCapRetry + 1);

    mockNow(tCap + HOUR_MS + 10_000 + CACHE_TTL_MS);
    usageResponse = { kind: "ok", usedPercent: 52 };
    await expect(firstProvider()).resolves.toMatchObject({
      id: providerId,
      subscriptionUsage: { fiveHour: { usedPercent: 52 } },
    });
    expect(usageHeaders).toHaveLength(afterCapRetry + 2);
  });

  it("sends shipped CLI headers on Claude Code requests and backs off on 429, 401, and 403 while preserving partial profile metadata", async () => {
    const start = Date.UTC(2030, 0, 9, 12, 0, 0);
    mockNow(start);
    const actor = createBddApi(context).user({
      orgId: `org_claude_backoff_${randomUUID()}`,
    });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const token = `sk-ant-oat-${randomUUID()}`;
    const profileHeaders: Headers[] = [];
    const usageHeaders: Headers[] = [];

    let profileMode: "pro" | "ultra" | "empty" | "403" | "429" | "network" =
      "ultra";
    let usageMode:
      | { readonly kind: "ok"; readonly utilization: number }
      | { readonly kind: "429"; readonly retryAfter?: string }
      | { readonly kind: "401" }
      | { readonly kind: "403" }
      | { readonly kind: "500" }
      | { readonly kind: "network" } = {
      kind: "429",
      retryAfter: "180",
    };

    server.use(
      http.get("https://api.anthropic.com/api/oauth/profile", ({ request }) => {
        profileHeaders.push(request.headers);
        if (profileMode === "network") {
          return HttpResponse.error();
        }
        if (profileMode === "403") {
          return HttpResponse.json({ error: "forbidden" }, { status: 403 });
        }
        if (profileMode === "429") {
          return HttpResponse.json(
            { error: "rate_limited" },
            { status: 429, headers: { "retry-after": "9000" } },
          );
        }
        if (profileMode === "empty") {
          return HttpResponse.json({});
        }
        return HttpResponse.json({
          account: {
            uuid: "acc_claude_backoff",
            email: actor.email,
            has_claude_max: profileMode === "ultra",
            has_claude_pro: profileMode === "pro",
          },
          organization: {
            uuid: "org_claude_backoff",
            name: "Claude Backoff Org",
            organization_type:
              profileMode === "ultra" ? "claude_max" : "claude_pro",
            rate_limit_tier:
              profileMode === "ultra"
                ? "default_claude_max_20x"
                : "default_claude_pro",
          },
        });
      }),
      http.get("https://api.anthropic.com/api/oauth/usage", ({ request }) => {
        usageHeaders.push(request.headers);
        if (usageMode.kind === "network") {
          return HttpResponse.error();
        }
        if (usageMode.kind === "429") {
          return HttpResponse.json(
            { error: "rate_limited" },
            {
              status: 429,
              headers:
                usageMode.retryAfter !== undefined
                  ? { "retry-after": usageMode.retryAfter }
                  : undefined,
            },
          );
        }
        if (usageMode.kind === "401") {
          return HttpResponse.json({ error: "unauthorized" }, { status: 401 });
        }
        if (usageMode.kind === "403") {
          return HttpResponse.json({ error: "forbidden" }, { status: 403 });
        }
        if (usageMode.kind === "500") {
          return HttpResponse.json({ error: "internal" }, { status: 500 });
        }
        return HttpResponse.json({
          five_hour: {
            utilization: usageMode.utilization,
            resets_at: new Date(now() + 5 * HOUR_MS).toISOString(),
          },
          seven_day: {
            utilization: 20,
            resets_at: new Date(now() + 7 * DAY_MS).toISOString(),
          },
        });
      }),
    );

    await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: token,
        },
      }),
      [201],
    );

    // 1. Partial profile 200 + usage 429 (Retry-After: 180) saves planType AND backs off 180s.
    await expect(firstProvider()).resolves.toMatchObject({
      planType: "ultra",
      subscriptionUsage: null,
    });
    expect(profileHeaders).toHaveLength(2);
    expect(usageHeaders).toHaveLength(1);
    for (const captured of profileHeaders) {
      expect(captured.get("authorization")).toBe(`Bearer ${token}`);
      expect(captured.get("accept")).toBe("application/json, text/plain, */*");
      expect(captured.get("cache-control")).toBe("no-cache");
      expect(captured.get("content-type")).toBe("application/json");
      expect(captured.get("user-agent")).toBe("claude-code/2.1.353");
      expect(captured.get("anthropic-beta")).toBeNull();
    }
    expect(usageHeaders[0]?.get("authorization")).toBe(`Bearer ${token}`);
    expect(usageHeaders[0]?.get("accept")).toBe(
      "application/json, text/plain, */*",
    );
    expect(usageHeaders[0]?.get("content-type")).toBe("application/json");
    expect(usageHeaders[0]?.get("user-agent")).toBe(
      "claude-cli/2.1.353 (external, sdk-cli)",
    );
    expect(usageHeaders[0]?.get("anthropic-beta")).toBe("oauth-2025-04-20");
    expect(usageHeaders[0]?.get("cache-control")).toBeNull();

    mockNow(start + 179_000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(1);

    // A manual forceRefresh that gets profile 200 + usage 500 preserves the active 429 cooldown.
    usageMode = { kind: "500" };
    await firstSubscription(true);
    expect(usageHeaders).toHaveLength(2);
    mockNow(start + 179_500);
    await firstProvider();
    expect(usageHeaders).toHaveLength(2);

    // 2. Empty profile 200 (no planType) + usage 429 (missing Retry-After) applies 60s floor.
    const tEmpty = start + 180_000;
    mockNow(tEmpty);
    profileMode = "empty";
    usageMode = { kind: "429" };
    await firstProvider();
    expect(usageHeaders).toHaveLength(3);
    mockNow(tEmpty + 59_000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(3);

    // 3. Partial profile 200 + usage 401 applies 60-minute auth cooldown.
    const t401 = tEmpty + 60_000;
    mockNow(t401);
    profileMode = "pro";
    usageMode = { kind: "401" };
    await expect(firstProvider()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: null,
    });
    expect(usageHeaders).toHaveLength(4);
    mockNow(t401 + HOUR_MS - 1000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(4);

    // 4. Both profile 403 and usage 403 apply 60-minute auth cooldown; forceRefresh recovers on 200.
    const t403 = t401 + HOUR_MS;
    mockNow(t403);
    profileMode = "403";
    usageMode = { kind: "403" };
    await firstProvider();
    expect(usageHeaders).toHaveLength(5);
    mockNow(t403 + HOUR_MS - 1000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(5);

    profileMode = "pro";
    usageMode = { kind: "ok", utilization: 33 };
    await expect(firstSubscription(true)).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { usedPercent: 33 } },
    });
    expect(usageHeaders).toHaveLength(6);

    // 5. Both profile 429 and usage 429 clamp Retry-After: 9000 to the 60-minute cap.
    const tBoth429 = t403 + HOUR_MS - 1000 + CACHE_TTL_MS;
    mockNow(tBoth429);
    profileMode = "429";
    usageMode = { kind: "429", retryAfter: "9000" };
    await firstProvider();
    expect(usageHeaders).toHaveLength(7);
    mockNow(tBoth429 + HOUR_MS - 1000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(7);
    mockNow(tBoth429 + HOUR_MS);
    profileMode = "pro";
    usageMode = { kind: "ok", utilization: 19 };
    await expect(firstProvider()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { usedPercent: 19 } },
    });
    expect(usageHeaders).toHaveLength(8);

    // 6. Both profile 429 (9000s -> 60m) and usage 429 (180s) prioritize usage Retry-After.
    const tUsagePrecedence = tBoth429 + HOUR_MS + CACHE_TTL_MS;
    mockNow(tUsagePrecedence);
    profileMode = "429";
    usageMode = { kind: "429", retryAfter: "180" };
    await expect(firstProvider()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: null,
    });
    expect(usageHeaders).toHaveLength(9);
    mockNow(tUsagePrecedence + 179_000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(9);

    // 7. Profile 429 + usage transport failure falls back to profile 429 cooldown.
    const tProfile429UsageNet = tUsagePrecedence + 180_000;
    mockNow(tProfile429UsageNet);
    profileMode = "429";
    usageMode = { kind: "network" };
    await expect(firstProvider()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: null,
    });
    expect(usageHeaders).toHaveLength(10);
    mockNow(tProfile429UsageNet + HOUR_MS - 1000);
    await firstProvider();
    expect(usageHeaders).toHaveLength(10);

    // 8. Simultaneous profile + usage transport failures apply no cooldown and recover immediately.
    const tBothNet = tProfile429UsageNet + HOUR_MS;
    mockNow(tBothNet);
    profileMode = "network";
    usageMode = { kind: "network" };
    await expect(firstProvider()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: null,
    });
    expect(usageHeaders).toHaveLength(11);

    profileMode = "pro";
    usageMode = { kind: "ok", utilization: 27 };
    await expect(firstProvider()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { usedPercent: 27 } },
    });
    expect(usageHeaders).toHaveLength(12);
  });

  it("seeds Claude Code 429 backoff on device sign-in while preserving profile metadata", async () => {
    const start = Date.UTC(2030, 0, 10, 12, 0, 0);
    mockNow(start);
    const actor = createBddApi(context).user({
      orgId: `org_claude_connect_429_${randomUUID()}`,
    });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    mockClaudeCodeTokenEndpoint({
      accountEmail: actor.email,
      organizationName: "Claude Connect 429 Org",
    });

    let usageCalls = 0;
    let usageRateLimited = true;
    server.use(
      http.get("https://api.anthropic.com/api/oauth/usage", () => {
        usageCalls += 1;
        if (usageRateLimited) {
          return HttpResponse.json(
            { error: "rate_limited" },
            { status: 429, headers: { "retry-after": "180" } },
          );
        }
        return HttpResponse.json({
          five_hour: {
            utilization: 24,
            resets_at: new Date(now() + 5 * HOUR_MS).toISOString(),
          },
        });
      }),
    );

    const device = createAuthDeviceApiActions(context);
    const started = await device.requestClaudeCodeStart(
      actor,
      "personal",
      [200],
    );
    if (started.status !== 200) {
      throw new Error("Expected Claude Code device auth to start");
    }
    const state = new URL(started.body.browserUrl).searchParams.get("state");
    if (!state) {
      throw new Error("Expected Claude Code OAuth state");
    }
    const completed = await device.requestClaudeCodeComplete(
      actor,
      started.body.sessionToken,
      `auth_code_connect_429#${state}`,
      [200],
    );
    expect(completed.body).toMatchObject({
      status: "complete",
      provider: {
        type: "claude-code-oauth-token",
        workspaceName: "Claude Connect 429 Org",
        planType: "pro",
      },
    });
    expect(usageCalls).toBe(1);

    mockNow(start + 179_000);
    await firstProvider();
    expect(usageCalls).toBe(1);

    usageRateLimited = false;
    mockNow(start + 180_000);
    await expect(firstProvider()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { usedPercent: 24 } },
    });
    expect(usageCalls).toBe(2);
  });

  it("avoids duplicate Claude Code profile calls when both profile and usage return 429 on device sign-in", async () => {
    const start = Date.UTC(2030, 0, 10, 13, 0, 0);
    mockNow(start);
    const actor = createBddApi(context).user({
      orgId: `org_claude_connect_both_429_${randomUUID()}`,
    });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    mockClaudeCodeTokenEndpoint({
      accountEmail: actor.email,
      organizationName: "Claude Connect Both 429 Org",
    });

    let profileCalls = 0;
    let usageCalls = 0;
    let rateLimited = true;
    server.use(
      http.get("https://api.anthropic.com/api/oauth/profile", () => {
        profileCalls += 1;
        if (rateLimited) {
          return HttpResponse.json(
            { error: "rate_limited" },
            { status: 429, headers: { "retry-after": "180" } },
          );
        }
        return HttpResponse.json({
          account: {
            uuid: "00000000-0000-4000-8000-000000000429",
            email: actor.email,
            has_claude_pro: true,
          },
          organization: {
            uuid: "00000000-0000-4000-8000-000000000430",
            name: "Claude Connect Both 429 Org",
            organization_type: "claude_pro",
          },
        });
      }),
      http.get("https://api.anthropic.com/api/oauth/usage", () => {
        usageCalls += 1;
        if (rateLimited) {
          return HttpResponse.json(
            { error: "rate_limited" },
            { status: 429, headers: { "retry-after": "180" } },
          );
        }
        return HttpResponse.json({
          five_hour: {
            utilization: 31,
            resets_at: new Date(now() + 5 * HOUR_MS).toISOString(),
          },
        });
      }),
    );

    const device = createAuthDeviceApiActions(context);
    const started = await device.requestClaudeCodeStart(
      actor,
      "personal",
      [200],
    );
    if (started.status !== 200) {
      throw new Error("Expected Claude Code device auth to start");
    }
    const state = new URL(started.body.browserUrl).searchParams.get("state");
    if (!state) {
      throw new Error("Expected Claude Code OAuth state");
    }
    const completed = await device.requestClaudeCodeComplete(
      actor,
      started.body.sessionToken,
      `auth_code_connect_both_429#${state}`,
      [200],
    );
    expect(completed.body).toMatchObject({
      status: "complete",
      provider: {
        type: "claude-code-oauth-token",
        accountEmail: null,
        planType: null,
      },
    });
    expect(profileCalls).toBe(1);
    expect(usageCalls).toBe(1);

    mockNow(start + 179_000);
    await firstProvider();
    expect(profileCalls).toBe(1);
    expect(usageCalls).toBe(1);

    rateLimited = false;
    mockNow(start + 180_000);
    await expect(firstProvider()).resolves.toMatchObject({
      accountEmail: actor.email,
      planType: "pro",
      subscriptionUsage: { fiveHour: { usedPercent: 31 } },
    });
    expect(profileCalls).toBe(2);
    expect(usageCalls).toBe(2);
  });

  it("seeds Claude Code 429 backoff on direct token upsert when profile returns 429", async () => {
    const start = Date.UTC(2030, 0, 10, 14, 0, 0);
    mockNow(start);
    const actor = createBddApi(context).user({
      orgId: `org_claude_upsert_429_${randomUUID()}`,
    });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );

    let profileCalls = 0;
    let usageCalls = 0;
    let rateLimited = true;
    server.use(
      http.get("https://api.anthropic.com/api/oauth/profile", () => {
        profileCalls += 1;
        if (rateLimited) {
          return HttpResponse.json(
            { error: "rate_limited" },
            { status: 429, headers: { "retry-after": "180" } },
          );
        }
        return HttpResponse.json({
          account: {
            uuid: "00000000-0000-4000-8000-000000000431",
            email: actor.email,
            has_claude_pro: true,
          },
          organization: {
            uuid: "00000000-0000-4000-8000-000000000432",
            name: "Claude Upsert 429 Org",
            organization_type: "claude_pro",
          },
        });
      }),
      http.get("https://api.anthropic.com/api/oauth/usage", () => {
        usageCalls += 1;
        return HttpResponse.json({
          five_hour: {
            utilization: 44,
            resets_at: new Date(now() + 5 * HOUR_MS).toISOString(),
          },
        });
      }),
    );

    const upserted = await accept(
      app()(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: `sk-ant-oat01-${randomUUID()}`,
        },
      }),
      [201],
    );
    expect(upserted.body).toMatchObject({
      created: true,
      provider: {
        type: "claude-code-oauth-token",
        accountEmail: null,
        planType: null,
      },
    });
    expect(profileCalls).toBe(1);
    expect(usageCalls).toBe(0);

    mockNow(start + 179_000);
    await firstProvider();
    expect(profileCalls).toBe(1);
    expect(usageCalls).toBe(0);

    rateLimited = false;
    mockNow(start + 180_000);
    await expect(firstProvider()).resolves.toMatchObject({
      accountEmail: actor.email,
      planType: "pro",
      subscriptionUsage: { fiveHour: { usedPercent: 44 } },
    });
    expect(profileCalls).toBe(2);
    expect(usageCalls).toBe(1);
  });
});
