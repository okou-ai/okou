import { randomUUID } from "node:crypto";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import {
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { beforeEach, describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { antigravityDeviceAuthRoutes } from "../antigravity-device-auth";
import { cronProcessSubscriptionUsageQueriesRoutes } from "../cron-process-subscription-usage-queries";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { meModelProvidersListRoutes } from "../me-model-providers-list";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";
import { mockSecretKmsHttp } from "./helpers/secret-kms-http";
import {
  mockSubscriptionProbeWorker,
  runSubscriptionUsageProbeCron,
} from "./helpers/subscription-probe-worker";

const context = testContext();
const mocks = createRouteMocks(context);

const routes = Object.freeze([
  ...antigravityDeviceAuthRoutes,
  ...meModelProvidersListRoutes,
  ...meModelProviderAccountRoutes,
  ...cronProcessSubscriptionUsageQueriesRoutes,
]);

function mockGoogleOAuth() {
  const refreshRequests: URLSearchParams[] = [];
  let revokeRefreshGrant = false;
  server.use(
    http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      if (form.get("grant_type") === "refresh_token") {
        refreshRequests.push(form);
        if (revokeRefreshGrant) {
          return HttpResponse.json({ error: "invalid_grant" }, { status: 400 });
        }
        return HttpResponse.json({
          access_token: `test-google-usage-access-${refreshRequests.length}`,
          expires_in: 3599,
          token_type: "Bearer",
        });
      }
      return HttpResponse.json({
        access_token: "test-google-sign-in-access",
        refresh_token: "test-google-refresh",
        expires_in: 3599,
        scope:
          "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/userinfo.profile https://www.googleapis.com/auth/cclog https://www.googleapis.com/auth/experimentsandconfigs https://www.googleapis.com/auth/aicode",
      });
    }),
    http.get("https://www.googleapis.com/oauth2/v1/userinfo", () => {
      return HttpResponse.json({ id: "4242", email: "pilot@gmail.com" });
    }),
  );
  return {
    refreshRequests,
    revokeGrant() {
      revokeRefreshGrant = true;
    },
  };
}

function authHeaders() {
  return { authorization: "Bearer clerk-session" };
}

async function connectGoogleAccount(
  app: Awaited<ReturnType<typeof setupApp>>,
): Promise<{
  readonly orgId: string;
  readonly userId: string;
}> {
  const actor = {
    orgId: createUniqueStaffOrgIdFixture(),
    userId: `user_agy_usage_${randomUUID().slice(0, 8)}`,
  };
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GeminiAntigravity]: true,
  });
  mocks.clerk.session(actor.userId, actor.orgId);
  const deviceAuthClient = app(antigravityDeviceAuthContract);
  const started = await accept(
    deviceAuthClient.start({ headers: authHeaders(), body: {} }),
    [200],
  );
  const redirect = new URL("http://localhost:51121/oauth-callback");
  redirect.searchParams.set(
    "state",
    new URL(started.body.browserUrl).searchParams.get("state") ?? "",
  );
  redirect.searchParams.set("code", "4/0AeaYSHB-code");
  await accept(
    deviceAuthClient.complete({
      headers: authHeaders(),
      body: {
        sessionToken: started.body.sessionToken,
        authorizationCode: redirect.toString(),
      },
    }),
    [200],
  );
  return actor;
}

async function listGoogleAccount(
  app: Awaited<ReturnType<typeof setupApp>>,
  forceRefresh = false,
) {
  const listed = await accept(
    app(personalModelProvidersMainContract).list({
      headers: authHeaders(),
      ...(forceRefresh ? { query: { refresh: "true" } } : {}),
    }),
    [200],
  );
  return listed.body.modelProviders.find((provider) => {
    return provider.type === "antigravity";
  });
}

function inHours(hours: number): string {
  return new Date(now() + hours * 60 * 60 * 1000).toISOString();
}

describe("Google AI subscription usage via Cloudflare probe worker", () => {
  beforeEach(() => {
    mockSecretKmsHttp();
    mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", "agy-client.example");
    mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", "agy-client-secret");
  });

  it("populates Google AI plan and 5-hour/weekly windows via queued probe + cron without direct Cloud Code calls", async () => {
    const app = await setupApp({ context, routes, isolatePg: true });
    const fiveHourReset = inHours(3);
    const weeklyReset = inHours(72);
    mockGoogleOAuth();
    const probe = mockSubscriptionProbeWorker({
      onUsage(body) {
        expect(body.provider).toBe("antigravity");
        expect(body.accessToken).toBe("test-google-sign-in-access");
        return HttpResponse.json({
          status: "ok",
          snapshot: {
            planType: "pro",
            subscriptionResetPeriod: "weekly",
            subscriptionNextResetAt: weeklyReset,
            subscriptionUsage: {
              fiveHour: {
                usedPercent: 60,
                remainingPercent: 40,
                resetAt: fiveHourReset,
                windowSeconds: 18_000,
              },
              weekly: {
                usedPercent: 10,
                remainingPercent: 90,
                resetAt: weeklyReset,
                windowSeconds: 604_800,
              },
            },
          },
        });
      },
    });

    await connectGoogleAccount(app);
    // Initial list enqueues probe and returns immediately without hitting probe worker inline.
    const initial = await listGoogleAccount(app);
    expect(initial?.subscriptionUsage ?? null).toBeNull();
    expect(probe.usageCalls).toHaveLength(0);

    const tick = await runSubscriptionUsageProbeCron(app);
    expect(tick).toMatchObject({ claimed: 1, completed: 1, failed: 0 });
    expect(probe.usageCalls).toHaveLength(1);

    await expect(listGoogleAccount(app)).resolves.toMatchObject({
      planType: "pro",
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: weeklyReset,
      subscriptionUsage: {
        fiveHour: {
          usedPercent: 60,
          remainingPercent: 40,
          resetAt: fiveHourReset,
          windowSeconds: 18_000,
        },
        weekly: {
          usedPercent: 10,
          remainingPercent: 90,
          resetAt: weeklyReset,
          windowSeconds: 604_800,
        },
      },
    });
  });

  it("reuses cached access tokens, forces one Google OAuth refresh on probe auth_error, and marks needsReconnect if refresh fails", async () => {
    const app = await setupApp({ context, routes, isolatePg: true });
    const baseTimeMs = Math.floor(now() / 1000) * 1000;
    mockNow(baseTimeMs);
    const resetAt = inHours(4);
    const { refreshRequests, revokeGrant } = mockGoogleOAuth();
    let minAcceptedGeneration = 0;

    const probe = mockSubscriptionProbeWorker({
      onUsage(body) {
        const token = String(body.accessToken ?? "");
        const generation =
          token === "test-google-sign-in-access"
            ? 0
            : Number(/^test-google-usage-access-(\d+)$/.exec(token)?.[1] ?? -1);
        if (generation < minAcceptedGeneration) {
          return HttpResponse.json({
            status: "auth_error",
            errorCode: "auth_rejected",
            message: "token rejected",
          });
        }
        return HttpResponse.json({
          status: "ok",
          snapshot: {
            planType: "pro",
            subscriptionResetPeriod: "5-hour window",
            subscriptionNextResetAt: resetAt,
            subscriptionUsage: {
              fiveHour: {
                usedPercent: 20,
                remainingPercent: 80,
                resetAt,
                windowSeconds: 18_000,
              },
              weekly: null,
            },
          },
        });
      },
    });

    await connectGoogleAccount(app);
    await listGoogleAccount(app);
    await runSubscriptionUsageProbeCron(app);
    expect(refreshRequests).toHaveLength(0);
    expect(probe.usageCalls).toHaveLength(1);

    // Early upstream revocation triggers one forced OAuth refresh and retries probe.
    mockNow(baseTimeMs + 6 * 60 * 1000);
    minAcceptedGeneration = 1;
    await listGoogleAccount(app);
    const retryTick = await runSubscriptionUsageProbeCron(app);
    expect(retryTick).toMatchObject({ claimed: 1, completed: 1, failed: 0 });
    expect(refreshRequests).toHaveLength(1);

    // Revoking refresh grant too marks needsReconnect cleanly.
    mockNow(baseTimeMs + 12 * 60 * 1000);
    minAcceptedGeneration = 2;
    revokeGrant();
    await listGoogleAccount(app);
    const failTick = await runSubscriptionUsageProbeCron(app);
    expect(failTick).toMatchObject({ claimed: 1, completed: 0, failed: 1 });
    await expect(listGoogleAccount(app)).resolves.toMatchObject({
      needsReconnect: true,
      lastRefreshErrorCode: "invalid_grant",
    });
  });

  it("retains persisted planType when subsequent probes fail and supports single-account refresh queueing", async () => {
    const app = await setupApp({ context, routes, isolatePg: true });
    const baseTimeMs = Math.floor(now() / 1000) * 1000;
    mockNow(baseTimeMs);
    const resetAt = inHours(4);
    mockGoogleOAuth();
    let mode: "ok" | "error" | "ultra" = "ok";

    mockSubscriptionProbeWorker({
      onUsage() {
        if (mode === "error") {
          return HttpResponse.json({
            status: "error",
            errorCode: "cli_nonzero_exit",
            message: "temporary failure",
          });
        }
        return HttpResponse.json({
          status: "ok",
          snapshot: {
            planType: mode === "ultra" ? "ultra" : "pro",
            subscriptionResetPeriod: "5-hour window",
            subscriptionNextResetAt: resetAt,
            subscriptionUsage: {
              fiveHour: {
                usedPercent: 30,
                remainingPercent: 70,
                resetAt,
                windowSeconds: 18_000,
              },
              weekly: null,
            },
          },
        });
      },
    });

    await connectGoogleAccount(app);
    await listGoogleAccount(app);
    await runSubscriptionUsageProbeCron(app);
    const proAccount = await listGoogleAccount(app);
    expect(proAccount).toMatchObject({ planType: "pro" });
    if (!proAccount) {
      throw new Error("Expected connected Antigravity account");
    }

    // Post-TTL failed probe retains persisted planType.
    mockNow(baseTimeMs + 6 * 60 * 1000);
    mode = "error";
    await listGoogleAccount(app);
    await runSubscriptionUsageProbeCron(app);
    await expect(listGoogleAccount(app)).resolves.toMatchObject({
      planType: "pro",
      needsReconnect: false,
    });

    // Single-account GET enqueues refresh and cron upgrades planType to ultra.
    mode = "ultra";
    await accept(
      app(personalSubscriptionsContract).get({
        headers: authHeaders(),
        params: { id: proAccount.id },
      }),
      [200],
    );
    await runSubscriptionUsageProbeCron(app);
    await expect(listGoogleAccount(app)).resolves.toMatchObject({
      planType: "ultra",
    });
  });
});
