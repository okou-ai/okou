import { randomUUID } from "node:crypto";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersByTypeContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { cronProcessSubscriptionUsageQueriesRoutes } from "../cron-process-subscription-usage-queries";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { meModelProvidersResetSubscriptionRoutes } from "../me-model-providers-reset-subscription";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { createBddApi } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createRouteMocks } from "./helpers/route-test";
import {
  mockSubscriptionProbeWorker,
  runSubscriptionUsageProbeCron,
} from "./helpers/subscription-probe-worker";

const CACHE_TTL_MS = 5 * 60 * 1000;

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const routes = Object.freeze([
  ...cronProcessSubscriptionUsageQueriesRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProvidersListRoutes,
  ...meModelProvidersUpsertRoutes,
  ...meModelProviderAccountRoutes,
  ...meModelProvidersResetSubscriptionRoutes,
]);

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

describe("Queued subscription usage probe and cache lifecycle", () => {
  it("enqueues deduplicated usage queries on cache miss/expiry/force-refresh and updates cache via cron + Ably", async () => {
    const app = await setupApp({ context, routes, isolatePg: true });
    const start = Date.UTC(2030, 0, 1, 12, 0, 0);
    mockNow(start);
    const actor = createBddApi(context).user({
      orgId: `org_usage_queue_${randomUUID()}`,
    });
    const codexAccountId = `codex-queue-${randomUUID()}`;

    let codexUsedPercent = 20;
    let codexBalance = 500;
    let claudeUsedPercent = 15;

    const probe = mockSubscriptionProbeWorker({
      onUsage(body) {
        if (body.provider === "codex-oauth-token") {
          return HttpResponse.json({
            status: "ok",
            snapshot: {
              planType: "pro",
              subscriptionResetPeriod: "5-hour window",
              subscriptionNextResetAt: "2030-01-01T17:00:00.000Z",
              subscriptionUsage: {
                fiveHour: {
                  usedPercent: codexUsedPercent,
                  remainingPercent: 100 - codexUsedPercent,
                  resetAt: "2030-01-01T17:00:00.000Z",
                  windowSeconds: 18_000,
                },
                weekly: null,
              },
              subscriptionCredits: { unlimited: false, balance: codexBalance },
              subscriptionResetCredits: 2,
              subscriptionResetCreditsNextExpiresAt: new Date(
                start + 60_000,
              ).toISOString(),
            },
          });
        }
        return HttpResponse.json({
          status: "ok",
          snapshot: {
            planType: "ultra",
            subscriptionResetPeriod: "5-hour window",
            subscriptionNextResetAt: "2030-01-01T17:00:00.000Z",
            subscriptionUsage: {
              fiveHour: {
                usedPercent: claudeUsedPercent,
                remainingPercent: 100 - claudeUsedPercent,
                resetAt: "2030-01-01T17:00:00.000Z",
                windowSeconds: 18_000,
              },
              weekly: null,
            },
          },
        });
      },
    });

    const codexId = await connectCodexAccount(actor, codexAccountId);
    const claudeConnected = await accept(
      app(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: `sk-ant-oat-${randomUUID()}`,
        },
      }),
      [201],
    );
    const claudeId = claudeConnected.body.provider.id;

    // 1. Two back-to-back list reads enqueue only ONE active pending query per account
    //    and make zero inline probe worker calls.
    await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(probe.usageCalls).toHaveLength(0);

    // 2. Minute cron claims exactly 2 deduplicated queries, calls the Cloudflare probe worker,
    //    persists cache, and publishes Ably reload.
    const tick1 = await runSubscriptionUsageProbeCron(app);
    expect(tick1).toMatchObject({ claimed: 2, completed: 2, failed: 0 });
    expect(probe.usageCalls).toHaveLength(2);

    // 3. Subsequent list read within TTL serves cached usage and enqueues 0 jobs,
    //    while dropping an expired reset-credit expiry timestamp.
    codexUsedPercent = 80;
    codexBalance = 100;
    claudeUsedPercent = 90;
    mockNow(start + CACHE_TTL_MS - 1);
    const cached = await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(cached.body.subscriptions).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: codexId,
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 20 }),
          }),
          subscriptionCredits: { balance: 500, unlimited: false },
          subscriptionResetCredits: 2,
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
    const tickNoop = await runSubscriptionUsageProbeCron(app);
    expect(tickNoop.claimed).toBe(0);

    // 4. Force refresh enqueues new pending queries while returning last cached snapshot.
    const forceTime = start + CACHE_TTL_MS - 1;
    await accept(
      app(thirdPartySubscriptionsMainContract).list({
        headers,
        query: { refresh: "true" },
      }),
      [200],
    );
    const tick2 = await runSubscriptionUsageProbeCron(app);
    expect(tick2).toMatchObject({ claimed: 2, completed: 2, failed: 0 });

    const afterForce = await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(afterForce.body.subscriptions).toStrictEqual(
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

    // 5. After 5-minute TTL elapses, normal list read enqueues a refresh.
    codexUsedPercent = 95;
    claudeUsedPercent = 99;
    mockNow(forceTime + CACHE_TTL_MS);
    await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    const tick3 = await runSubscriptionUsageProbeCron(app);
    expect(tick3).toMatchObject({ claimed: 2, completed: 2, failed: 0 });
  });

  it("routes Codex reset-credit consumption through the probe worker and updates cache", async () => {
    const app = await setupApp({ context, routes, isolatePg: true });
    const start = Date.UTC(2030, 0, 2, 12, 0, 0);
    mockNow(start);
    const actor = createBddApi(context).user({
      orgId: `org_codex_reset_${randomUUID()}`,
    });
    const codexAccountId = `codex-reset-${randomUUID()}`;
    const idempotencyKey = randomUUID();

    const probe = mockSubscriptionProbeWorker({
      onCodexResetConsume(body) {
        expect(body.accountId).toBe(codexAccountId);
        expect(body.idempotencyKey).toBe(idempotencyKey);
        return HttpResponse.json({
          status: "ok",
          outcome: "reset",
          snapshot: {
            planType: "pro",
            subscriptionUsage: {
              fiveHour: {
                usedPercent: 0,
                remainingPercent: 100,
                resetAt: "2030-01-02T17:00:00.000Z",
                windowSeconds: 18_000,
              },
              weekly: null,
            },
            subscriptionResetCredits: 1,
            subscriptionResetCreditsNextExpiresAt: "2030-02-01T00:00:00.000Z",
          },
        });
      },
    });

    const codexId = await connectCodexAccount(actor, codexAccountId);

    const resetRes = await accept(
      app(personalModelProvidersByTypeContract).resetSubscriptionUsage({
        headers,
        params: { type: "codex-oauth-token" },
        body: { idempotencyKey },
      }),
      [200],
    );
    expect(resetRes.body).toStrictEqual({ outcome: "reset" });
    expect(probe.consumeCalls).toHaveLength(1);

    const listed = await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    expect(listed.body.subscriptions).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: codexId,
          subscriptionResetCredits: 1,
          subscriptionResetCreditsNextExpiresAt: "2030-02-01T00:00:00.000Z",
          subscriptionUsage: expect.objectContaining({
            fiveHour: expect.objectContaining({ usedPercent: 0 }),
          }),
        }),
      ]),
    );

    const accountReset = await accept(
      app(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
        headers,
        params: { id: codexId },
        body: { idempotencyKey },
      }),
      [200],
    );
    expect(accountReset.body).toStrictEqual({ outcome: "reset" });
    expect(probe.consumeCalls).toHaveLength(2);
  });

  it("marks queued jobs failed cleanly when SUBSCRIPTION_PROBE_WORKER_URL is unset and allows re-enqueue on next read", async () => {
    const app = await setupApp({ context, routes, isolatePg: true });
    const start = Date.UTC(2030, 0, 3, 12, 0, 0);
    mockNow(start);
    mockOptionalEnv("SUBSCRIPTION_PROBE_WORKER_URL", undefined);
    const actor = createBddApi(context).user({
      orgId: `org_probe_unconfigured_${randomUUID()}`,
    });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    await accept(
      app(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: `sk-ant-oat-${randomUUID()}`,
        },
      }),
      [201],
    );

    await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );

    const tick = await runSubscriptionUsageProbeCron(app);
    expect(tick).toMatchObject({ claimed: 1, completed: 0, failed: 1 });

    // Once configured, the next read enqueues a fresh pending job that succeeds.
    mockSubscriptionProbeWorker({
      onUsage() {
        return HttpResponse.json({
          status: "ok",
          snapshot: { planType: "pro", subscriptionUsage: null },
        });
      },
    });
    await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    const recoveredTick = await runSubscriptionUsageProbeCron(app);
    expect(recoveredTick).toMatchObject({
      claimed: 1,
      completed: 1,
      failed: 0,
    });
  });
});
