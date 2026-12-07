import { randomUUID } from "node:crypto";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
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
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProvidersListRoutes,
  ...meModelProvidersUpsertRoutes,
  ...meModelProviderAccountRoutes,
]);

function app() {
  return setupApp({ context, routes });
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

  it("recovers from a 401 on a cached Codex access token with one forced refresh, reuses concurrently rotated tokens, and surfaces terminal refresh rejection", async () => {
    const start = Date.UTC(2030, 0, 3, 12, 0, 0);
    mockNow(start);
    const actor = createBddApi(context).user({
      orgId: `org_codex_401_recovery_${randomUUID()}`,
    });
    const codexAccountId = `codex-401-${randomUUID()}`;
    const codexId = await connectCodexAccount(actor, codexAccountId);

    const seenAuthHeaders: string[] = [];
    let refreshCount = 0;
    let minAcceptedGeneration = 1;
    let rejectRefreshGrant = false;
    let initialUsageCalls = 0;
    const firstInitialUsageEntered = createDeferredPromise<void>(
      context.signal,
    );
    const secondInitialUsageEntered = createDeferredPromise<void>(
      context.signal,
    );
    const releaseFirstInitialUsage = createDeferredPromise<void>(
      context.signal,
    );
    const releaseSecondInitialUsage = createDeferredPromise<void>(
      context.signal,
    );
    const creditExpiryIso = new Date(start + 120_000).toISOString();

    server.use(
      http.post("https://auth.openai.com/oauth/token", () => {
        refreshCount += 1;
        if (rejectRefreshGrant) {
          return HttpResponse.json(
            {
              error: {
                code: "refresh_token_reused",
                message: "Refresh token already used",
              },
            },
            { status: 401 },
          );
        }
        return HttpResponse.json({
          access_token: `refreshed-codex-usage-token-${refreshCount}`,
          refresh_token: `rotated-codex-refresh-${refreshCount}`,
          expires_in: 3600,
        });
      }),
      http.get(
        "https://chatgpt.com/backend-api/wham/usage",
        async ({ request }) => {
          const auth = request.headers.get("authorization") ?? "";
          seenAuthHeaders.push(auth);
          const match = /^Bearer refreshed-codex-usage-token-(\d+)$/.exec(auth);
          const generation = match ? Number(match[1]) : 0;
          if (generation === 0) {
            initialUsageCalls += 1;
            if (initialUsageCalls === 1) {
              if (!firstInitialUsageEntered.settled()) {
                firstInitialUsageEntered.resolve();
              }
              await releaseFirstInitialUsage.promise;
            } else if (initialUsageCalls === 2) {
              if (!secondInitialUsageEntered.settled()) {
                secondInitialUsageEntered.resolve();
              }
              await releaseSecondInitialUsage.promise;
            }
          }
          if (generation < minAcceptedGeneration) {
            return HttpResponse.json({ detail: "revoked" }, { status: 401 });
          }
          return HttpResponse.json({
            plan_type: "pro",
            credits: {
              has_credits: true,
              unlimited: false,
              balance: "250.0000",
            },
            rate_limit_reset_credits: { available_count: 1 },
            rate_limit: {
              primary_window: {
                used_percent: 35,
                limit_window_seconds: 18_000,
                reset_at: 1_900_000_000,
              },
            },
          });
        },
      ),
      http.get(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        () => {
          return HttpResponse.json({
            credits: [{ status: "available", expires_at: creditExpiryIso }],
          });
        },
      ),
    );

    // 1. Two concurrent list() calls read the same cached initial token and get 401:
    //    caller 1 forces 1 refresh; caller 2 adopts the rotated stored token via
    //    rejectedAccessToken without calling OpenAI token refresh a second time.
    const pendingRequests: Promise<unknown>[] = [];
    const concurrentRecovery = await settleIncludingAbort(async () => {
      const firstPending = accept(
        app()(thirdPartySubscriptionsMainContract).list({ headers }),
        [200],
      );
      pendingRequests.push(firstPending);
      await Promise.race([
        firstInitialUsageEntered.promise,
        firstPending.then(() => {
          if (!firstInitialUsageEntered.settled()) {
            throw new Error(
              "The first Codex usage request did not reach upstream",
            );
          }
        }),
      ]);
      const secondPending = accept(
        app()(thirdPartySubscriptionsMainContract).list({ headers }),
        [200],
      );
      pendingRequests.push(secondPending);
      await Promise.race([
        secondInitialUsageEntered.promise,
        secondPending.then(() => {
          if (!secondInitialUsageEntered.settled()) {
            throw new Error(
              "The second Codex usage request did not reach upstream",
            );
          }
        }),
      ]);
      releaseFirstInitialUsage.resolve();
      const recovered = await firstPending;
      expect(refreshCount).toBe(1);
      releaseSecondInitialUsage.resolve();
      const coalesced = await secondPending;
      return { recovered, coalesced };
    });
    if (!releaseFirstInitialUsage.settled()) {
      releaseFirstInitialUsage.resolve();
    }
    if (!releaseSecondInitialUsage.settled()) {
      releaseSecondInitialUsage.resolve();
    }
    await Promise.allSettled(pendingRequests);
    if (!concurrentRecovery.ok) {
      throw concurrentRecovery.error;
    }
    const { recovered, coalesced } = concurrentRecovery.value;
    expect(refreshCount).toBe(1);
    expect(seenAuthHeaders).toHaveLength(4);
    expect(seenAuthHeaders.slice(2)).toStrictEqual([
      "Bearer refreshed-codex-usage-token-1",
      "Bearer refreshed-codex-usage-token-1",
    ]);
    for (const response of [recovered, coalesced]) {
      expect(response.body.subscriptions[0]).toMatchObject({
        id: codexId,
        needsReconnect: false,
        subscriptionUsage: expect.objectContaining({
          fiveHour: expect.objectContaining({ usedPercent: 35 }),
        }),
        subscriptionResetCredits: 1,
        subscriptionResetCreditsNextExpiresAt: creditExpiryIso,
        subscriptionUsageCachedAt: new Date(start).toISOString(),
      });
    }

    // 2. If the freshly refreshed token also returns 401, do not loop a second refresh.
    mockNow(start + CACHE_TTL_MS);
    minAcceptedGeneration = 99;
    const authHeadersBeforePersistent401 = seenAuthHeaders.length;
    const persistent401 = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(refreshCount).toBe(2);
    expect(seenAuthHeaders.slice(authHeadersBeforePersistent401)).toStrictEqual(
      [
        "Bearer refreshed-codex-usage-token-1",
        "Bearer refreshed-codex-usage-token-2",
      ],
    );
    expect(persistent401.body.subscriptions[0]).toMatchObject({
      id: codexId,
      needsReconnect: false,
      subscriptionUsageCachedAt: null,
    });

    // 3. When the forced refresh itself hits a terminal grant rejection, immediately surface needsReconnect.
    mockNow(start + 2 * CACHE_TTL_MS);
    rejectRefreshGrant = true;
    const terminal = await accept(
      app()(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(refreshCount).toBe(3);
    expect(terminal.body.subscriptions[0]).toMatchObject({
      id: codexId,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_reused",
    });
  });
});
