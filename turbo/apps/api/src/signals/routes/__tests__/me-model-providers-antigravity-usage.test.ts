import { randomUUID } from "node:crypto";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import {
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { antigravityDeviceAuthRoutes } from "../model-provider-device-auth";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";
import { mockSecretKmsHttp } from "./helpers/secret-kms-http";

const context = testContext();
const mocks = createRouteMocks(context);
const deviceAuthClient = setupApp({
  context,
  routes: antigravityDeviceAuthRoutes,
})(antigravityDeviceAuthContract);
const providersListClient = setupApp({
  context,
  routes: [...meModelProvidersListRoutes, ...meModelProvidersUpsertRoutes],
})(personalModelProvidersMainContract);
const thirdPartySubscriptionsClient = setupApp({
  context,
  routes: meThirdPartySubscriptionsListRoutes,
})(thirdPartySubscriptionsMainContract);
const subscriptionsClient = setupApp({
  context,
  routes: meModelProviderAccountRoutes,
})(personalSubscriptionsContract);
// MSW reads ":name" in a path string as a parameter, so match the exact
// Cloud Code method URLs with regular expressions.
const LOAD_CODE_ASSIST =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:loadCodeAssist$/;
const RETRIEVE_USER_QUOTA_SUMMARY =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:retrieveUserQuotaSummary$/;
const AUTH_RETRY_AFTER_MS = 60 * 60 * 1000;

interface QuotaSummaryBucketFixture {
  readonly bucketId: string;
  readonly displayName?: string;
  readonly window?: string;
  readonly remainingFraction?: number;
  readonly disabled?: boolean;
  readonly resetTime?: string;
}

interface QuotaSummaryGroupFixture {
  readonly displayName: string;
  readonly buckets: readonly QuotaSummaryBucketFixture[];
}

interface GoogleQuota {
  readonly tier: { readonly id: string; readonly name: string };
  readonly groups: readonly QuotaSummaryGroupFixture[];
}

/** Google signs in once, then serves the plan and quota per Settings read. */
function mockGoogle(quota: GoogleQuota, beforeRefresh?: () => Promise<void>) {
  const quotaRequests: unknown[] = [];
  const refreshRequests: URLSearchParams[] = [];
  let revokeRefreshGrant = false;
  let minAcceptedRefreshGeneration = 0;
  let currentTier = quota.tier;
  let currentGroups = quota.groups;
  let cloudCodeErrorStatus: number | null = null;
  server.use(
    http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      if (form.get("grant_type") === "refresh_token") {
        refreshRequests.push(form);
        await beforeRefresh?.();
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
    http.post(LOAD_CODE_ASSIST, ({ request }) => {
      if (cloudCodeErrorStatus !== null) {
        return HttpResponse.json(
          { error: "upstream_error" },
          { status: cloudCodeErrorStatus },
        );
      }
      const auth = request.headers.get("authorization") ?? "";
      let generation = -1;
      if (auth === "Bearer test-google-sign-in-access") {
        generation = 0;
      } else {
        const match = /^Bearer test-google-usage-access-(\d+)$/.exec(auth);
        if (match) {
          generation = Number(match[1]);
        }
      }
      if (generation < minAcceptedRefreshGeneration) {
        return new HttpResponse(null, { status: 401 });
      }
      return HttpResponse.json({
        cloudaicompanionProject: "agy-project-1",
        currentTier: { id: "standard-tier", name: "Standard" },
        paidTier: currentTier,
      });
    }),
    http.post(RETRIEVE_USER_QUOTA_SUMMARY, async ({ request }) => {
      if (cloudCodeErrorStatus !== null) {
        return HttpResponse.json(
          { error: "upstream_error" },
          { status: cloudCodeErrorStatus },
        );
      }
      quotaRequests.push(await request.json());
      return HttpResponse.json({ groups: currentGroups });
    }),
  );
  return {
    quotaRequests,
    refreshRequests,
    invalidateAccessTokensBefore(generation: number) {
      minAcceptedRefreshGeneration = generation;
    },
    revokeGrant() {
      revokeRefreshGrant = true;
    },
    setTier(tier: GoogleQuota["tier"]) {
      currentTier = tier;
    },
    setGroups(groups: GoogleQuota["groups"]) {
      currentGroups = groups;
    },
    setCloudCodeErrorStatus(status: number | null) {
      cloudCodeErrorStatus = status;
    },
  };
}

function authHeaders() {
  return { authorization: "Bearer clerk-session" };
}

async function completeGoogleSignIn(modelProviderId?: string): Promise<void> {
  const started = await accept(
    deviceAuthClient.start({
      headers: authHeaders(),
      body: modelProviderId ? { mode: "reconnect", modelProviderId } : {},
    }),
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
}

async function connectGoogleAccount(): Promise<{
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
  await completeGoogleSignIn();
  return actor;
}

async function listGoogleAccount() {
  const listed = await accept(
    providersListClient.list({ headers: authHeaders() }),
    [200],
  );
  return listed.body.modelProviders.find((provider) => {
    return provider.type === "antigravity";
  });
}

function inHours(hours: number): string {
  return new Date(now() + hours * 60 * 60 * 1000).toISOString();
}

describe("Google AI subscription usage", () => {
  beforeEach(() => {
    mockSecretKmsHttp();
    mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", "agy-client.example");
    mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", "agy-client-secret");
  });

  it("shows the Google AI plan and the tightest Gemini 5-hour quota from the summary", async () => {
    const carbonReset = inHours(3);
    const { quotaRequests } = mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h-primary",
              window: "5h",
              remainingFraction: 0.75,
              resetTime: inHours(2),
            },
            {
              bucketId: "gemini-5h-tight",
              window: "5h",
              remainingFraction: 0.4,
              resetTime: carbonReset,
            },
            {
              bucketId: "gemini-5h-unmeasured",
              window: "5h",
              resetTime: inHours(1),
            },
            {
              bucketId: "gemini-5h-elapsed",
              window: "5h",
              remainingFraction: 0,
              resetTime: inHours(-1),
            },
            {
              bucketId: "gemini-5h-disabled",
              window: "5h",
              remainingFraction: 0,
              disabled: true,
              resetTime: inHours(1),
            },
          ],
        },
        // Third-party and Argon preview pools are excluded from Gemini quota.
        {
          displayName: "Claude & GPT",
          buckets: [
            {
              bucketId: "claude-5h",
              window: "5h",
              remainingFraction: 0,
              resetTime: inHours(1),
            },
          ],
        },
        {
          displayName: "Gemini Argon Preview",
          buckets: [
            {
              bucketId: "argon-5h",
              window: "5h",
              remainingFraction: 0.1,
              resetTime: inHours(1),
            },
          ],
        },
      ],
    });
    await connectGoogleAccount();

    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: carbonReset,
      subscriptionUsage: {
        fiveHour: {
          usedPercent: 60,
          remainingPercent: 40,
          resetAt: carbonReset,
          windowSeconds: 18_000,
        },
        weekly: null,
      },
    });
    expect(quotaRequests).toStrictEqual([{ project: "agy-project-1" }]);
  });

  it("maps weekly quota summary windows and weekly reset metadata", async () => {
    const weeklyReset = inHours(72);
    mockGoogle({
      tier: { id: "free-tier", name: "Antigravity Free" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-weekly",
              window: "7d",
              remainingFraction: 0.9,
              resetTime: weeklyReset,
            },
          ],
        },
      ],
    });
    await connectGoogleAccount();

    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "free",
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: weeklyReset,
      subscriptionUsage: {
        fiveHour: null,
        weekly: {
          usedPercent: 10,
          remainingPercent: 90,
          resetAt: weeklyReset,
          windowSeconds: 604_800,
        },
      },
    });
  });

  it("backs off for 60 minutes after the optional sign-in read is denied and permits explicit refresh", async () => {
    const baseTimeMs = now();
    mockNow(baseTimeMs);
    const { quotaRequests } = mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h-primary",
              window: "5h",
              remainingFraction: 0.8,
            },
          ],
        },
      ],
    });
    let deniedQuotaRequests = 0;
    server.use(
      http.post(
        LOAD_CODE_ASSIST,
        () => {
          return HttpResponse.json(
            {
              error: {
                details: [
                  {
                    "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                    reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
                  },
                ],
              },
            },
            { status: 403 },
          );
        },
        { once: true },
      ),
      http.post(
        RETRIEVE_USER_QUOTA_SUMMARY,
        () => {
          deniedQuotaRequests += 1;
          return HttpResponse.text("Forbidden", { status: 403 });
        },
        { once: true },
      ),
    );
    await connectGoogleAccount();

    const account = await listGoogleAccount();
    if (!account) {
      throw new Error("Expected the connected Antigravity account");
    }
    expect(account).toMatchObject({
      isActive: true,
      needsReconnect: false,
      planType: null,
      subscriptionUsageCachedAt: null,
    });
    expect(deniedQuotaRequests).toBe(0);
    expect(quotaRequests).toHaveLength(0);

    // Ordinary reads stay backed off past the old 60-second window up to 60m - 1ms.
    mockNow(baseTimeMs + AUTH_RETRY_AFTER_MS - 1);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      id: account.id,
      needsReconnect: false,
      planType: null,
      subscriptionUsageCachedAt: null,
    });
    expect(deniedQuotaRequests).toBe(0);
    expect(quotaRequests).toHaveLength(0);

    // Explicit refresh bypasses backoff; another 403 extends backoff for a fresh 60 minutes.
    const manual = await accept(
      providersListClient.list({
        headers: authHeaders(),
        query: { refresh: "true" },
      }),
      [200],
    );
    expect(manual.body.modelProviders).toContainEqual(
      expect.objectContaining({ id: account.id, needsReconnect: false }),
    );
    expect(deniedQuotaRequests).toBe(1);
    mockNow(baseTimeMs + 2 * AUTH_RETRY_AFTER_MS - 2);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      id: account.id,
      needsReconnect: false,
      subscriptionUsageCachedAt: null,
    });
    expect(quotaRequests).toHaveLength(0);

    // Single-account detail probe bypasses backoff and clears it on 200 recovery.
    const recovered = await accept(
      subscriptionsClient.get({
        headers: authHeaders(),
        params: { id: account.id },
      }),
      [200],
    );
    expect(recovered.body).toMatchObject({
      needsReconnect: false,
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 80 } },
    });
    await expect(listGoogleAccount()).resolves.toMatchObject(recovered.body);
    expect(quotaRequests).toHaveLength(1);
  });

  it("clears the quota denial backoff when a forced refresh succeeds with plan-only metadata", async () => {
    const baseTimeMs = now();
    mockNow(baseTimeMs);
    const { quotaRequests } = mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h-primary",
              window: "5h",
              remainingFraction: 0.8,
            },
          ],
        },
      ],
    });
    server.use(
      http.post(
        LOAD_CODE_ASSIST,
        () => {
          return HttpResponse.text("Forbidden", { status: 403 });
        },
        { once: true },
      ),
    );
    await connectGoogleAccount();

    // Still inside the 60-minute backoff (past the old 60s window): an ordinary read skips Cloud Code.
    mockNow(baseTimeMs + 5 * 60_000);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: null,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    expect(quotaRequests).toHaveLength(0);

    // Forced refresh succeeds with 200 plan-only metadata, clearing backoff.
    mockNow(baseTimeMs + 10 * 60_000);
    server.use(
      http.post(
        RETRIEVE_USER_QUOTA_SUMMARY,
        () => {
          return HttpResponse.json({ groups: [] });
        },
        { once: true },
      ),
    );
    const forced = await accept(
      providersListClient.list({
        headers: authHeaders(),
        query: { refresh: "true" },
      }),
      [200],
    );
    expect(forced.body.modelProviders).toContainEqual(
      expect.objectContaining({
        planType: "pro",
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
      }),
    );

    // Next ordinary read before the old 60-minute deadline probes again and picks up quota.
    mockNow(baseTimeMs + 11 * 60_000);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 80 } },
    });
    expect(quotaRequests).toHaveLength(1);
  });

  it("shares a 60-minute quota denial backoff after token renewal across both automatic list routes", async () => {
    const baseTimeMs = now();
    mockNow(baseTimeMs);
    const { quotaRequests, refreshRequests } = mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h-primary",
              window: "5h",
              remainingFraction: 0.8,
            },
          ],
        },
      ],
    });
    await connectGoogleAccount();
    const firstRefreshMs = baseTimeMs + 61 * 60_000;
    mockNow(firstRefreshMs);
    let deniedQuotaRequests = 0;
    server.use(
      http.post(
        RETRIEVE_USER_QUOTA_SUMMARY,
        () => {
          deniedQuotaRequests += 1;
          return HttpResponse.text("Forbidden", { status: 403 });
        },
        { once: true },
      ),
    );
    const fallback = {
      isActive: true,
      needsReconnect: false,
      planType: "pro",
      subscriptionUsageCachedAt: null,
    };
    await expect(listGoogleAccount()).resolves.toMatchObject(fallback);
    expect(deniedQuotaRequests).toBe(1);
    expect(refreshRequests).toHaveLength(1);

    mockNow(firstRefreshMs + AUTH_RETRY_AFTER_MS - 1);
    const [listed, provider] = await Promise.all([
      accept(
        thirdPartySubscriptionsClient.list({ headers: authHeaders() }),
        [200],
      ),
      listGoogleAccount(),
    ]);
    expect(listed.body.subscriptions).toContainEqual(
      expect.objectContaining(fallback),
    );
    expect(provider).toMatchObject(fallback);
    expect(quotaRequests).toHaveLength(1);
    expect(refreshRequests).toHaveLength(1);

    const recoveredAt = firstRefreshMs + AUTH_RETRY_AFTER_MS;
    mockNow(recoveredAt);
    const recovered = await listGoogleAccount();
    if (!recovered) {
      throw new Error("Expected the connected Antigravity account");
    }
    expect(recovered).toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 80 } },
    });
    expect(quotaRequests).toHaveLength(2);
    expect(refreshRequests).toHaveLength(2);

    // A 403 during refresh must not clear tokenExpiresAt, so a detail probe
    // while the cached access token is still valid reuses it without refreshing.
    mockNow(recoveredAt + 6 * 60_000);
    server.use(
      http.post(
        RETRIEVE_USER_QUOTA_SUMMARY,
        () => {
          deniedQuotaRequests += 1;
          return HttpResponse.text("Forbidden", { status: 403 });
        },
        { once: true },
      ),
    );
    await expect(listGoogleAccount()).resolves.toMatchObject(fallback);
    expect(deniedQuotaRequests).toBe(2);
    expect(refreshRequests).toHaveLength(2);

    const probed = await accept(
      subscriptionsClient.get({
        headers: authHeaders(),
        params: { id: recovered.id },
      }),
      [200],
    );
    expect(probed.body).toMatchObject({
      id: recovered.id,
      needsReconnect: false,
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 80 } },
    });
    expect(quotaRequests).toHaveLength(3);
    expect(refreshRequests).toHaveLength(2);
  });

  it("clears an active 60-minute quota denial backoff when the account reconnects", async () => {
    const baseTimeMs = now();
    mockNow(baseTimeMs);
    const { quotaRequests } = mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h-primary",
              window: "5h",
              remainingFraction: 0.8,
            },
          ],
        },
      ],
    });
    server.use(
      http.post(
        LOAD_CODE_ASSIST,
        () => {
          return HttpResponse.text("Forbidden", { status: 403 });
        },
        { once: true },
      ),
    );
    await connectGoogleAccount();

    mockNow(baseTimeMs + 5 * 60_000);
    const denied = await listGoogleAccount();
    if (!denied) {
      throw new Error("Expected the connected Antigravity account");
    }
    expect(denied).toMatchObject({
      needsReconnect: false,
      planType: null,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    expect(quotaRequests).toHaveLength(0);

    // Reconnecting with a 200 plan-only read clears the active backoff immediately.
    mockNow(baseTimeMs + 10 * 60_000);
    server.use(
      http.post(
        RETRIEVE_USER_QUOTA_SUMMARY,
        () => {
          return HttpResponse.json({ groups: [] });
        },
        { once: true },
      ),
    );
    await completeGoogleSignIn(denied.id);

    mockNow(baseTimeMs + 11 * 60_000);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      id: denied.id,
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 80 } },
    });
    expect(quotaRequests).toHaveLength(1);
  });

  it("reuses cached access tokens across usage refreshes and forces refresh when a cached token returns 401", async () => {
    const baseTimeMs = Math.floor(now() / 1000) * 1000;
    mockNow(baseTimeMs);
    const resetAt = inHours(4);
    const {
      quotaRequests,
      refreshRequests,
      invalidateAccessTokensBefore,
      revokeGrant,
    } = mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h-primary",
              window: "5h",
              remainingFraction: 0.8,
              resetTime: resetAt,
            },
          ],
        },
      ],
    });
    await connectGoogleAccount();

    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      needsReconnect: false,
    });
    expect(quotaRequests).toHaveLength(1);
    expect(refreshRequests).toHaveLength(0);

    // Advance past the 5-minute usage cache TTL while the initial sign-in access token stays valid.
    mockNow(baseTimeMs + 6 * 60 * 1000);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      needsReconnect: false,
    });
    expect(quotaRequests).toHaveLength(2);
    expect(refreshRequests).toHaveLength(0);

    // Early upstream revocation of the cached access token triggers one forced refresh and recovers.
    mockNow(baseTimeMs + 12 * 60 * 1000);
    invalidateAccessTokensBefore(1);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      needsReconnect: false,
    });
    expect(quotaRequests).toHaveLength(3);
    expect(refreshRequests).toHaveLength(1);

    // Revoking the underlying refresh grant as well immediately surfaces needsReconnect.
    mockNow(baseTimeMs + 18 * 60 * 1000);
    invalidateAccessTokensBefore(2);
    revokeGrant();
    await expect(listGoogleAccount()).resolves.toMatchObject({
      needsReconnect: true,
      lastRefreshErrorCode: "invalid_grant",
    });
    expect(quotaRequests).toHaveLength(3);
    expect(refreshRequests).toHaveLength(2);
  });

  it("keeps the published Google plan when an abandoned read finishes after its replacement", async () => {
    const start = now();
    const groups = [
      {
        displayName: "Gemini",
        buckets: [
          { bucketId: "gemini-5h", window: "5h", remainingFraction: 0.7 },
        ],
      },
    ];
    const google = mockGoogle({ tier: { id: "free", name: "Free" }, groups });
    await connectGoogleAccount();

    const quotaEntered = createDeferredPromise<void>(context.signal);
    const releaseQuota = createDeferredPromise<void>(context.signal);
    server.use(
      http.post(
        RETRIEVE_USER_QUOTA_SUMMARY,
        async () => {
          quotaEntered.resolve();
          await releaseQuota.promise;
          return HttpResponse.json({ groups });
        },
        { once: true },
      ),
    );
    mockNow(start + 6 * 60_000);
    google.setTier({ id: "pro", name: "Pro" });
    const earlier = listGoogleAccount();
    await Promise.race([
      quotaEntered.promise,
      earlier.then(() => {
        throw new Error("The first refresh completed before requesting quota");
      }),
    ]);
    const newerAt = start + 7 * 60_000;
    mockNow(newerAt);
    google.setTier({ id: "ultra", name: "Ultra" });
    const newer = await settleIncludingAbort(listGoogleAccount());
    releaseQuota.resolve();
    const superseded = await earlier;
    if (!newer.ok) {
      throw newer.error;
    }
    const published = {
      planType: "ultra",
      subscriptionUsageCachedAt: new Date(newerAt).toISOString(),
    };
    expect(newer.value).toMatchObject(published);
    expect(superseded).toMatchObject(published);

    const cached = await listGoogleAccount();
    mockNow(start + 13 * 60_000);
    google.setCloudCodeErrorStatus(503);
    const afterExpiry = await listGoogleAccount();
    expect(cached).toMatchObject(published);
    expect(afterExpiry).toMatchObject({
      planType: "ultra",
      subscriptionUsageCachedAt: null,
    });
  });

  it("publishes Claude usage while overlapping lists share a pending Google token renewal", async () => {
    const start = Date.UTC(2029, 0, 1);
    mockNow(start);
    const groups = [
      {
        displayName: "Gemini",
        buckets: [
          { bucketId: "gemini-5h", window: "5h", remainingFraction: 0.7 },
        ],
      },
    ];
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    const google = mockGoogle(
      { tier: { id: "free", name: "Free" }, groups },
      async () => {
        entered.resolve();
        await release.promise;
      },
    );
    await connectGoogleAccount();
    const claude = mockClaudeCodeTokenEndpoint();
    await accept(
      providersListClient.upsert({
        headers: authHeaders(),
        body: {
          type: "claude-code-oauth-token",
          secret: `sk-ant-oat-${randomUUID()}`,
        },
      }),
      [201],
    );
    const refreshAt = start + 61 * 60_000;
    mockNow(refreshAt);
    google.setTier({ id: "pro", name: "Pro" });
    const first = listGoogleAccount();
    await entered.promise;
    // Google stays pending for every poll. Claude may still be publishing.
    context.mocks.signalTimers.delay.mockImplementation((_ms, options) => {
      options?.signal?.throwIfAborted();
      return Promise.resolve();
    });
    const other = await settleIncludingAbort(
      vi.waitUntil(async () => {
        const { body } = await accept(
          thirdPartySubscriptionsClient.list({ headers: authHeaders() }),
          [200],
        );
        const claudeRow = body.subscriptions.find((row) => {
          return row.type === "claude-code-oauth-token";
        });
        if (claudeRow?.subscriptionUsageCachedAt === null) {
          return undefined;
        }
        return { claudeRow, subscriptions: body.subscriptions };
      }),
    );
    release.resolve();
    const result = await first;
    if (!other.ok) {
      throw other.error;
    }
    const { subscriptions, claudeRow } = other.value;
    expect(
      subscriptions.find((row) => {
        return row.type === "antigravity";
      }),
    ).toMatchObject({
      subscriptionUsageCachedAt: null,
    });
    expect(claudeRow).toMatchObject({
      subscriptionUsage: { fiveHour: { usedPercent: 12 } },
      subscriptionUsageCachedAt: new Date(refreshAt).toISOString(),
    });
    expect(result).toMatchObject({ planType: "pro" });
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 70 } },
    });
    expect(google.refreshRequests).toHaveLength(1);
    expect(google.quotaRequests).toHaveLength(2);
    expect(claude.usage).toHaveLength(1);
  });

  it("persists plan_type on usage refresh to self-heal NULL rows and retains it when later refreshes fail or omit a known tier", async () => {
    const baseTimeMs = Math.floor(now() / 1000) * 1000;
    mockNow(baseTimeMs);
    const resetAt = inHours(4);
    const google = mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h-primary",
              window: "5h",
              remainingFraction: 0.7,
              resetTime: resetAt,
            },
          ],
        },
      ],
    });

    // Simulate an account created while Cloud Code was unavailable (plan_type = NULL).
    google.setCloudCodeErrorStatus(500);
    await connectGoogleAccount();
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: null,
      subscriptionResetPeriod: null,
      subscriptionNextResetAt: null,
    });

    // Next successful usage refresh self-heals the stored plan_type and reset columns.
    google.setCloudCodeErrorStatus(null);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: resetAt,
    });

    // After the 5-minute usage cache expires, a failed refresh retains the persisted plan_type.
    mockNow(baseTimeMs + 6 * 60 * 1000);
    google.setCloudCodeErrorStatus(503);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: resetAt,
      subscriptionUsageCachedAt: null,
    });

    // An unrecognized tier during refresh never overwrites the persisted plan_type with NULL.
    mockNow(baseTimeMs + 12 * 60 * 1000);
    google.setCloudCodeErrorStatus(null);
    google.setTier({ id: "mystery-tier", name: "Mystery" });
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: resetAt,
    });
    mockNow(baseTimeMs + 18 * 60 * 1000);
    google.setCloudCodeErrorStatus(500);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
    });

    // A recognized tier change updates the persisted plan_type cleanly.
    mockNow(baseTimeMs + 24 * 60 * 1000);
    google.setCloudCodeErrorStatus(null);
    google.setTier({ id: "g1-ultra-tier", name: "Google AI Ultra" });
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "ultra",
    });
    mockNow(baseTimeMs + 30 * 60 * 1000);
    google.setCloudCodeErrorStatus(500);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "ultra",
    });
  });

  it("applies and persists forced refreshes in the same millisecond or behind a slightly ahead cached timestamp", async () => {
    const baseTimeMs = Math.floor(now() / 1000) * 1000;
    mockNow(baseTimeMs);
    const google = mockGoogle({
      tier: { id: "free-tier", name: "Free" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h-primary",
              window: "5h",
              remainingFraction: 0.75,
              resetTime: inHours(3),
            },
          ],
        },
      ],
    });
    await connectGoogleAccount();

    // Same-millisecond ?refresh=true after connect must not lose to the initial snapshot.
    google.setTier({ id: "g1-pro-tier", name: "Google AI Pro" });
    const forcedList = await accept(
      providersListClient.list({
        headers: authHeaders(),
        query: { refresh: "true" },
      }),
      [200],
    );
    const proAccount = forcedList.body.modelProviders.find((provider) => {
      return provider.type === "antigravity";
    });
    expect(proAccount).toMatchObject({ planType: "pro" });
    if (!proAccount) {
      throw new Error("Expected connected Antigravity account");
    }

    // GET /api/me/subscriptions/:id forces refresh even if this worker's clock lags slightly.
    mockNow(baseTimeMs - 5);
    google.setTier({ id: "g1-ultra-tier", name: "Google AI Ultra" });
    const singleAccount = await accept(
      subscriptionsClient.get({
        headers: authHeaders(),
        params: { id: proAccount.id },
      }),
      [200],
    );
    expect(singleAccount.body).toMatchObject({ planType: "ultra" });

    // Persisted Ultra plan survives both immediate cache hit and post-TTL upstream outage.
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "ultra",
    });
    mockNow(baseTimeMs + 6 * 60 * 1000);
    google.setCloudCodeErrorStatus(503);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "ultra",
      subscriptionUsageCachedAt: null,
    });
  });

  it("does not record a measured cache timestamp when Google sign-in only returns reset metadata", async () => {
    const baseTimeMs = Math.floor(now() / 1000) * 1000;
    mockNow(baseTimeMs);
    const resetAt = inHours(3);
    const google = mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h-unmeasured",
              window: "5h",
              resetTime: resetAt,
            },
          ],
        },
      ],
    });
    await connectGoogleAccount();

    google.setGroups([
      {
        displayName: "Gemini",
        buckets: [
          {
            bucketId: "gemini-5h-primary",
            window: "5h",
            remainingFraction: 0.75,
            resetTime: resetAt,
          },
        ],
      },
    ]);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: resetAt,
      subscriptionUsage: {
        fiveHour: { remainingPercent: 75, usedPercent: 25 },
      },
      // Sign-in only had reset metadata, so the first measured quota keeps the
      // exact observation timestamp without a monotonic +1ms bump.
      subscriptionUsageCachedAt: new Date(baseTimeMs).toISOString(),
    });
    expect(google.quotaRequests).toHaveLength(2);
  });

  it("sends the shipped Antigravity CLI User-Agent and applies bounded 429 backoff on connect and refresh", async () => {
    const start = Date.UTC(2030, 0, 10, 12, 0, 0);
    mockNow(start);
    const expectedUserAgent =
      "antigravity/cli/1.5.31 (aidev_client; os_type=linux; arch=amd64; cl=1044443475; auth_method=consumer)";
    const loadHeaders: Headers[] = [];
    const quotaHeaders: Headers[] = [];
    let loadMode:
      | { readonly kind: "ok" }
      | { readonly kind: "429"; readonly retryAfter?: string } = {
      kind: "429",
      retryAfter: "180",
    };
    let quotaMode:
      | { readonly kind: "ok"; readonly remainingFraction: number }
      | { readonly kind: "429"; readonly retryAfter?: string } = {
      kind: "ok",
      remainingFraction: 0.75,
    };

    mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [],
    });
    server.use(
      http.post(LOAD_CODE_ASSIST, ({ request }) => {
        loadHeaders.push(request.headers);
        if (loadMode.kind === "429") {
          return HttpResponse.json(
            { error: "rate_limited" },
            {
              status: 429,
              headers:
                loadMode.retryAfter !== undefined
                  ? { "retry-after": loadMode.retryAfter }
                  : undefined,
            },
          );
        }
        return HttpResponse.json({
          cloudaicompanionProject: "agy-project-429",
          currentTier: { id: "standard-tier", name: "Standard" },
          paidTier: { id: "g1-pro-tier", name: "Google AI Pro" },
        });
      }),
      http.post(RETRIEVE_USER_QUOTA_SUMMARY, ({ request }) => {
        quotaHeaders.push(request.headers);
        if (quotaMode.kind === "429") {
          return HttpResponse.json(
            { error: "rate_limited" },
            {
              status: 429,
              headers:
                quotaMode.retryAfter !== undefined
                  ? { "retry-after": quotaMode.retryAfter }
                  : undefined,
            },
          );
        }
        return HttpResponse.json({
          groups: [
            {
              displayName: "Gemini",
              buckets: [
                {
                  bucketId: "gemini-5h-primary",
                  window: "5h",
                  remainingFraction: quotaMode.remainingFraction,
                  resetTime: inHours(4),
                },
              ],
            },
          ],
        });
      }),
    );

    // 1. Connect-time 429 with Retry-After: 180 seeds 180s backoff.
    await connectGoogleAccount();
    expect(loadHeaders).toHaveLength(1);
    expect(quotaHeaders).toHaveLength(0);

    mockNow(start + 179_000);
    await listGoogleAccount();
    expect(loadHeaders).toHaveLength(1);

    // At 180s, automatic read retries and succeeds with aligned headers on both calls.
    loadMode = { kind: "ok" };
    mockNow(start + 180_000);
    await expect(listGoogleAccount()).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 75 } },
    });
    expect(loadHeaders).toHaveLength(2);
    expect(quotaHeaders).toHaveLength(1);
    for (const captured of [...loadHeaders, ...quotaHeaders]) {
      expect(captured.get("user-agent")).toBe(expectedUserAgent);
      expect(captured.get("content-type")).toBe("application/json");
    }

    // 2. Runtime 429 on retrieveUserQuotaSummary without Retry-After applies 60s floor.
    const tFloor = start + 180_000 + 6 * 60_000;
    mockNow(tFloor);
    quotaMode = { kind: "429" };
    await listGoogleAccount();
    expect(loadHeaders).toHaveLength(3);
    expect(quotaHeaders).toHaveLength(2);

    mockNow(tFloor + 59_000);
    await listGoogleAccount();
    expect(loadHeaders).toHaveLength(3);
    expect(quotaHeaders).toHaveLength(2);

    // 3. Runtime 429 on loadCodeAssist with Retry-After: 7200 clamps to 60m cap.
    const tCap = tFloor + 60_000;
    mockNow(tCap);
    loadMode = { kind: "429", retryAfter: "7200" };
    await listGoogleAccount();
    expect(loadHeaders).toHaveLength(4);

    mockNow(tCap + AUTH_RETRY_AFTER_MS - 1000);
    await listGoogleAccount();
    expect(loadHeaders).toHaveLength(4);

    // Explicit refresh=true bypasses the active 429 cooldown and recovers on 200.
    loadMode = { kind: "ok" };
    quotaMode = { kind: "ok", remainingFraction: 0.6 };
    const forced = await accept(
      providersListClient.list({
        headers: authHeaders(),
        query: { refresh: "true" },
      }),
      [200],
    );
    expect(
      forced.body.modelProviders.find((provider) => {
        return provider.type === "antigravity";
      }),
    ).toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 60 } },
    });
    expect(loadHeaders).toHaveLength(5);
    expect(quotaHeaders).toHaveLength(3);

    // Another 429 with Retry-After: 7200 automatically retries at the 60-minute cap.
    const tCapAuto = tCap + AUTH_RETRY_AFTER_MS - 1000 + 6 * 60_000;
    mockNow(tCapAuto);
    loadMode = { kind: "429", retryAfter: "7200" };
    await listGoogleAccount();
    expect(loadHeaders).toHaveLength(6);

    mockNow(tCapAuto + AUTH_RETRY_AFTER_MS);
    loadMode = { kind: "ok" };
    quotaMode = { kind: "ok", remainingFraction: 0.5 };
    await expect(listGoogleAccount()).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { remainingPercent: 50 } },
    });
    expect(loadHeaders).toHaveLength(7);
    expect(quotaHeaders).toHaveLength(4);
  });

  it("skips quota summary and backs off for 60 minutes when loadCodeAssist reports ineligibleTiers", async () => {
    const baseTimeMs = Date.UTC(2030, 8, 1, 10, 0, 0);
    mockNow(baseTimeMs);
    mockGoogle({
      tier: { id: "g1-pro-tier", name: "Google AI Pro" },
      groups: [],
    });

    let loadCalls = 0;
    let quotaCalls = 0;
    let loadBody: Record<string, unknown> = {
      cloudaicompanionProject: "agy-project-ineligible",
      currentTier: { id: "standard-tier", name: "Standard" },
      paidTier: { id: "g1-pro-tier", name: "Google AI Pro" },
      ineligibleTiers: [
        {
          reasonCode: "INELIGIBLE_ACCOUNT",
          reasonMessage: "Your account is not eligible for this service.",
        },
      ],
    };
    let remainingFraction = 0.8;

    server.use(
      http.post(LOAD_CODE_ASSIST, () => {
        loadCalls += 1;
        return HttpResponse.json(loadBody);
      }),
      http.post(RETRIEVE_USER_QUOTA_SUMMARY, () => {
        quotaCalls += 1;
        return HttpResponse.json({
          groups: [
            {
              displayName: "Gemini",
              buckets: [
                {
                  bucketId: "gemini-5h-primary",
                  window: "5h",
                  remainingFraction,
                  resetTime: inHours(4),
                },
              ],
            },
          ],
        });
      }),
    );

    // Connect-time ineligible response skips retrieveUserQuotaSummary and arms 60m backoff.
    await connectGoogleAccount();
    expect(loadCalls).toBe(1);
    expect(quotaCalls).toBe(0);

    mockNow(baseTimeMs + AUTH_RETRY_AFTER_MS - 1000);
    const [thirdParty, provider] = await Promise.all([
      accept(
        thirdPartySubscriptionsClient.list({ headers: authHeaders() }),
        [200],
      ),
      listGoogleAccount(),
    ]);
    if (!provider) {
      throw new Error("Expected the connected Antigravity account");
    }
    const unavailable = {
      id: provider.id,
      needsReconnect: false,
      planType: null,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    };
    expect(provider).toMatchObject(unavailable);
    expect(thirdParty.body.subscriptions).toContainEqual(
      expect.objectContaining(unavailable),
    );
    expect(loadCalls).toBe(1);
    expect(quotaCalls).toBe(0);

    // Explicit refresh=true bypasses backoff, skips quota summary again, and re-arms 60m cooldown.
    const forcedAt = baseTimeMs + 10 * 60_000;
    mockNow(forcedAt);
    const forced = await accept(
      providersListClient.list({
        headers: authHeaders(),
        query: { refresh: "true" },
      }),
      [200],
    );
    expect(forced.body.modelProviders).toContainEqual(
      expect.objectContaining(unavailable),
    );
    expect(loadCalls).toBe(2);
    expect(quotaCalls).toBe(0);

    mockNow(forcedAt + AUTH_RETRY_AFTER_MS - 1000);
    await expect(listGoogleAccount()).resolves.toMatchObject(unavailable);
    expect(loadCalls).toBe(2);
    expect(quotaCalls).toBe(0);

    // Detail probe bypasses cooldown and recovers once loadCodeAssist has empty ineligibleTiers.
    loadBody = {
      cloudaicompanionProject: "agy-project-ineligible",
      currentTier: { id: "standard-tier", name: "Standard" },
      paidTier: { id: "g1-pro-tier", name: "Google AI Pro" },
      ineligibleTiers: [],
    };
    const detail = await accept(
      subscriptionsClient.get({
        headers: authHeaders(),
        params: { id: provider.id },
      }),
      [200],
    );
    expect(detail.body).toMatchObject({
      id: provider.id,
      needsReconnect: false,
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 80 } },
    });
    expect(loadCalls).toBe(3);
    expect(quotaCalls).toBe(1);

    // Runtime transition back to ineligible skips quota summary, backs off 60m, and auto-recovers after expiry.
    const staleAt = forcedAt + AUTH_RETRY_AFTER_MS - 1000 + 6 * 60_000;
    mockNow(staleAt);
    loadBody = {
      cloudaicompanionProject: "agy-project-ineligible",
      currentTier: { id: "free-tier", name: "Free" },
      ineligibleTiers: [{}],
    };
    await expect(listGoogleAccount()).resolves.toMatchObject({
      id: provider.id,
      needsReconnect: false,
      planType: "pro",
      subscriptionUsage: null,
    });
    expect(loadCalls).toBe(4);
    expect(quotaCalls).toBe(1);

    mockNow(staleAt + AUTH_RETRY_AFTER_MS - 1000);
    await listGoogleAccount();
    expect(loadCalls).toBe(4);
    expect(quotaCalls).toBe(1);

    mockNow(staleAt + AUTH_RETRY_AFTER_MS);
    loadBody = {
      cloudaicompanionProject: "agy-project-ineligible",
      currentTier: { id: "standard-tier", name: "Standard" },
      paidTier: { id: "g1-pro-tier", name: "Google AI Pro" },
      ineligibleTiers: [],
    };
    remainingFraction = 0.55;
    await expect(listGoogleAccount()).resolves.toMatchObject({
      id: provider.id,
      planType: "pro",
      subscriptionUsage: { fiveHour: { remainingPercent: 55 } },
    });
    expect(loadCalls).toBe(5);
    expect(quotaCalls).toBe(2);
  });

  it("skips quota summary and backs off when loadCodeAssist returns an un-onboarded payload without an active tier", async () => {
    const baseTimeMs = Date.UTC(2030, 8, 2, 10, 0, 0);
    mockNow(baseTimeMs);
    mockGoogle({
      tier: { id: "free-tier", name: "Free" },
      groups: [],
    });

    let loadCalls = 0;
    const quotaBodies: unknown[] = [];
    let loadBody: Record<string, unknown> = {
      allowedTiers: [{ id: "free-tier", isDefault: true }],
    };

    server.use(
      http.post(LOAD_CODE_ASSIST, () => {
        loadCalls += 1;
        return HttpResponse.json(loadBody);
      }),
      http.post(RETRIEVE_USER_QUOTA_SUMMARY, async ({ request }) => {
        quotaBodies.push(await request.json());
        return HttpResponse.json({
          groups: [
            {
              displayName: "Gemini",
              buckets: [
                {
                  bucketId: "gemini-5h-primary",
                  window: "5h",
                  remainingFraction: 0.7,
                  resetTime: inHours(4),
                },
              ],
            },
          ],
        });
      }),
    );

    await connectGoogleAccount();
    expect(loadCalls).toBe(1);
    expect(quotaBodies).toHaveLength(0);

    mockNow(baseTimeMs + 5 * 60_000);
    const unonboarded = await listGoogleAccount();
    if (!unonboarded) {
      throw new Error("Expected the connected Antigravity account");
    }
    expect(unonboarded).toMatchObject({
      needsReconnect: false,
      planType: null,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    expect(loadCalls).toBe(1);
    expect(quotaBodies).toHaveLength(0);

    // After 60m cooldown, an empty {} loadCodeAssist response also skips quota summary and re-arms backoff.
    const retryAt = baseTimeMs + AUTH_RETRY_AFTER_MS;
    mockNow(retryAt);
    loadBody = {};
    await expect(listGoogleAccount()).resolves.toMatchObject({
      id: unonboarded.id,
      needsReconnect: false,
      planType: null,
      subscriptionUsage: null,
    });
    expect(loadCalls).toBe(2);
    expect(quotaBodies).toHaveLength(0);

    mockNow(retryAt + 5 * 60_000);
    await listGoogleAccount();
    expect(loadCalls).toBe(2);
    expect(quotaBodies).toHaveLength(0);

    // Reconnecting after onboarding with an active tier (even without cloudaicompanionProject) recovers immediately.
    loadBody = {
      currentTier: { id: "free-tier", name: "Free" },
    };
    await completeGoogleSignIn(unonboarded.id);
    expect(loadCalls).toBe(3);
    expect(quotaBodies).toStrictEqual([{}]);

    await expect(listGoogleAccount()).resolves.toMatchObject({
      id: unonboarded.id,
      needsReconnect: false,
      planType: "free",
      subscriptionUsage: { fiveHour: { remainingPercent: 70 } },
    });
  });
});
