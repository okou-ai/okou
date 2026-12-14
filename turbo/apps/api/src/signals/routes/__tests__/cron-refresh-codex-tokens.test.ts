import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { cronRefreshCodexTokensContract } from "@okouai/api-contracts/contracts/cron";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { cronRefreshCodexTokensRoutes } from "../cron-refresh-codex-tokens";
import { meModelProvidersListRoutes } from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);

const CODEX_REFRESH_URL = "https://auth.openai.com/oauth/token";
const CODEX_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage";
const CODEX_RESET_CREDITS_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits";
const HOUR_MS = 60 * 60 * 1000;
const DAY_MS = 24 * HOUR_MS;
const BASE_TIME = Date.parse("2030-06-01T12:00:00Z");

const routes = Object.freeze([
  ...cronRefreshCodexTokensRoutes,
  ...meModelProvidersListRoutes,
  ...meModelProvidersUpsertRoutes,
]);

type TestApp = Awaited<ReturnType<typeof setupApp>>;

function encodeJwt(payload: Record<string, unknown>): string {
  const header = Buffer.from(
    JSON.stringify({ alg: "RS256", typ: "JWT" }),
  ).toString("base64url");
  const body = Buffer.from(JSON.stringify(payload)).toString("base64url");
  return `${header}.${body}.sig`;
}

function buildAuthJson(args: {
  readonly accountId: string;
  readonly email: string;
  readonly accessToken: string;
  readonly refreshToken: string;
  readonly expSeconds: number;
}): string {
  const idToken = encodeJwt({
    exp: args.expSeconds,
    email: args.email,
    "https://api.openai.com/auth": {
      chatgpt_account_id: args.accountId,
      chatgpt_plan_type: "pro",
    },
  });
  return JSON.stringify({
    tokens: {
      access_token: args.accessToken,
      refresh_token: args.refreshToken,
      account_id: args.accountId,
      id_token: idToken,
    },
  });
}

async function connectCodexMember(
  app: TestApp,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly accountId: string;
    readonly email: string;
    readonly accessToken: string;
    readonly refreshToken: string;
    readonly expSeconds: number;
  },
): Promise<string> {
  mocks.clerk.session(args.userId, args.orgId, "org:member");
  const created = await accept(
    app(personalModelProvidersMainContract).upsert({
      headers: { authorization: "Bearer clerk-session" },
      body: {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: buildAuthJson(args),
        },
      },
    }),
    [200, 201],
  );
  return created.body.provider.id;
}

async function listCodexProviders(
  app: TestApp,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly refresh?: boolean;
  },
) {
  mocks.clerk.session(args.userId, args.orgId, "org:member");
  const listed = await accept(
    app(personalModelProvidersMainContract).list({
      headers: { authorization: "Bearer clerk-session" },
      query: args.refresh ? { refresh: "true" } : {},
    }),
    [200],
  );
  return listed.body.modelProviders.filter((provider) => {
    return provider.type === "codex-oauth-token";
  });
}

describe("GET /api/cron/refresh-codex-tokens", () => {
  it("rejects requests without a valid cron secret", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    const app = setupApp({ context, routes });
    const response = await app(cronRefreshCodexTokensContract).refresh({
      headers: { authorization: "Bearer wrong-secret" },
    });
    expect(response.status).toBe(401);
  });

  it("refreshes shared refresh_token once and updates all sibling accounts across orgs", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const sharedRefreshToken = `rt_shared_${randomUUID()}`;
    const rotatedRefreshToken = `rt_rotated_${randomUUID()}`;
    const secondRotatedRefreshToken = `rt_rotated_2_${randomUUID()}`;
    const sharedAccountId = `acct_shared_${randomUUID()}`;
    const freshAccountId = `acct_fresh_${randomUUID()}`;
    const freshRefreshToken = `rt_fresh_${randomUUID()}`;

    const expSoonSeconds = Math.floor((BASE_TIME + 12 * HOUR_MS) / 1000);
    const expLaterSeconds = Math.floor((BASE_TIME + 3 * DAY_MS) / 1000);
    const expFarSeconds = Math.floor((BASE_TIME + 30 * DAY_MS) / 1000);
    const rotatedExpSeconds = Math.floor((BASE_TIME + 10 * DAY_MS) / 1000);
    const secondRotatedExpSeconds = Math.floor(
      (BASE_TIME + 20 * DAY_MS) / 1000,
    );

    const rotatedAccessToken = encodeJwt({
      exp: rotatedExpSeconds,
      jti: `at_rotated_${randomUUID()}`,
    });
    const secondRotatedAccessToken = encodeJwt({
      exp: secondRotatedExpSeconds,
      jti: `at_rotated_2_${randomUUID()}`,
    });

    const memberA = {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
    };
    const memberB = {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
    };
    const memberC = {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
    };

    // Sibling A expires within 24h; Sibling B shares the exact same refresh
    // token with a later expiry and must rotate in lockstep. Member C has a
    // separate refresh token expiring in 30 days and must not be refreshed.
    await connectCodexMember(app, {
      ...memberA,
      accountId: sharedAccountId,
      email: "shared@example.test",
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_a_old" }),
      refreshToken: sharedRefreshToken,
      expSeconds: expSoonSeconds,
    });
    await connectCodexMember(app, {
      ...memberB,
      accountId: sharedAccountId,
      email: "shared@example.test",
      accessToken: encodeJwt({ exp: expLaterSeconds, jti: "at_b_old" }),
      refreshToken: sharedRefreshToken,
      expSeconds: expLaterSeconds,
    });
    await connectCodexMember(app, {
      ...memberC,
      accountId: freshAccountId,
      email: "fresh@example.test",
      accessToken: encodeJwt({ exp: expFarSeconds, jti: "at_c_fresh" }),
      refreshToken: freshRefreshToken,
      expSeconds: expFarSeconds,
    });

    const refreshCalls: { clientId: unknown; refreshToken: unknown }[] = [];
    const seenUsageBearers: {
      accountId: string | null;
      auth: string | null;
    }[] = [];

    server.use(
      http.post(CODEX_REFRESH_URL, async ({ request }) => {
        const body = (await request.json()) as {
          client_id?: unknown;
          refresh_token?: unknown;
        };
        refreshCalls.push({
          clientId: body.client_id,
          refreshToken: body.refresh_token,
        });
        if (body.refresh_token === sharedRefreshToken) {
          // Omit expires_in to verify JWT exp fallback sets the 10-day expiry.
          return HttpResponse.json({
            access_token: rotatedAccessToken,
            refresh_token: rotatedRefreshToken,
          });
        }
        if (body.refresh_token === rotatedRefreshToken) {
          return HttpResponse.json({
            access_token: secondRotatedAccessToken,
            refresh_token: secondRotatedRefreshToken,
            expires_in: 10 * 24 * 3600,
          });
        }
        return HttpResponse.json(
          { error: { code: "refresh_token_reused", message: "reused" } },
          { status: 401 },
        );
      }),
      http.get(CODEX_USAGE_URL, ({ request }) => {
        seenUsageBearers.push({
          accountId: request.headers.get("chatgpt-account-id"),
          auth: request.headers.get("authorization"),
        });
        return HttpResponse.json({ plan_type: "pro" });
      }),
      http.get(CODEX_RESET_CREDITS_URL, () => {
        return HttpResponse.json({ credits: [] });
      }),
    );

    const firstRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(firstRun.body).toStrictEqual({
      checked: 2,
      groups: 1,
      refreshed: 1,
      updatedAccounts: 2,
      reconnectMarked: 0,
      failedGroups: 0,
    });
    expect(refreshCalls).toStrictEqual([
      { clientId: "codex-client-id", refreshToken: sharedRefreshToken },
    ]);

    // Running again immediately is a no-op because JWT exp extended expiry to +10d.
    const secondRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(secondRun.body).toStrictEqual({
      checked: 0,
      groups: 0,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 0,
      failedGroups: 0,
    });
    expect(refreshCalls).toHaveLength(1);

    // Both sibling accounts now use the rotated access token without calling refresh.
    await listCodexProviders(app, { ...memberA, refresh: true });
    await listCodexProviders(app, { ...memberB, refresh: true });
    expect(seenUsageBearers).toStrictEqual([
      { accountId: sharedAccountId, auth: `Bearer ${rotatedAccessToken}` },
      { accountId: sharedAccountId, auth: `Bearer ${rotatedAccessToken}` },
    ]);
    expect(refreshCalls).toHaveLength(1);

    // Advance to 9.5 days: the shared group enters the 24h window again and
    // refreshes once using the rotated refresh token.
    mockNow(BASE_TIME + 9 * DAY_MS + 12 * HOUR_MS);
    const thirdRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(thirdRun.body.refreshed).toBe(1);
    expect(thirdRun.body.updatedAccounts).toBe(2);
    expect(refreshCalls[1]).toStrictEqual({
      clientId: "codex-client-id",
      refreshToken: rotatedRefreshToken,
    });
  });

  it("marks every account in a shared refresh_token group for reconnect on terminal 401", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const revokedRefreshToken = `rt_revoked_${randomUUID()}`;
    const accountId = `acct_revoked_${randomUUID()}`;
    const expSoonSeconds = Math.floor((now() + 2 * HOUR_MS) / 1000);

    const memberA = {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
    };
    const memberB = {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
    };

    const idA = await connectCodexMember(app, {
      ...memberA,
      accountId,
      email: "revoked@example.test",
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_rev_a" }),
      refreshToken: revokedRefreshToken,
      expSeconds: expSoonSeconds,
    });
    const idB = await connectCodexMember(app, {
      ...memberB,
      accountId,
      email: "revoked@example.test",
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_rev_b" }),
      refreshToken: revokedRefreshToken,
      expSeconds: expSoonSeconds,
    });

    let refreshCount = 0;
    server.use(
      http.post(CODEX_REFRESH_URL, () => {
        refreshCount += 1;
        return HttpResponse.json(
          {
            error: {
              code: "refresh_token_invalidated",
              message: "Refresh token invalidated",
            },
          },
          { status: 401 },
        );
      }),
    );

    const result = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(result.body).toStrictEqual({
      checked: 2,
      groups: 1,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 2,
      failedGroups: 0,
    });
    expect(refreshCount).toBe(1);

    const [listedA] = await listCodexProviders(app, memberA);
    const [listedB] = await listCodexProviders(app, memberB);
    expect(listedA).toMatchObject({
      id: idA,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_invalidated",
    });
    expect(listedB).toMatchObject({
      id: idB,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_invalidated",
    });
  });

  it("leaves accounts untouched on transient upstream refresh errors", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const expSoonSeconds = Math.floor((now() + 2 * HOUR_MS) / 1000);
    const member = {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
    };
    const accountId = await connectCodexMember(app, {
      ...member,
      accountId: `acct_transient_${randomUUID()}`,
      email: "transient@example.test",
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_transient" }),
      refreshToken: `rt_transient_${randomUUID()}`,
      expSeconds: expSoonSeconds,
    });

    server.use(
      http.post(CODEX_REFRESH_URL, () => {
        return HttpResponse.json(
          { error: "upstream unavailable" },
          { status: 503 },
        );
      }),
    );

    const result = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(result.body).toStrictEqual({
      checked: 1,
      groups: 1,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 0,
      failedGroups: 1,
    });

    const [listed] = await listCodexProviders(app, member);
    expect(listed).toMatchObject({
      id: accountId,
      needsReconnect: false,
      lastRefreshErrorCode: null,
    });
  });

  it("marks accounts for reconnect and stops retrying on 401 refresh-token validation refusals", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const expSoonSeconds = Math.floor((now() + 2 * HOUR_MS) / 1000);
    const member = {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
    };
    const accountId = await connectCodexMember(app, {
      ...member,
      accountId: `acct_invalid_validation_${randomUUID()}`,
      email: "invalid-validation@example.test",
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_invalid_val" }),
      refreshToken: `rt_invalid_val_${randomUUID()}`,
      expSeconds: expSoonSeconds,
    });

    let refreshCount = 0;
    server.use(
      http.post(CODEX_REFRESH_URL, () => {
        refreshCount += 1;
        return HttpResponse.json(
          {
            error: {
              message:
                "Could not validate your refresh token. Please try signing in again.",
            },
          },
          { status: 401 },
        );
      }),
    );

    const firstRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(firstRun.body).toStrictEqual({
      checked: 1,
      groups: 1,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 1,
      failedGroups: 0,
    });
    expect(refreshCount).toBe(1);

    const [listed] = await listCodexProviders(app, member);
    expect(listed).toMatchObject({
      id: accountId,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_invalidated",
    });

    // Subsequent hourly cron runs must not retry an account already marked for reconnect.
    const secondRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(secondRun.body).toStrictEqual({
      checked: 0,
      groups: 0,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 0,
      failedGroups: 0,
    });
    expect(refreshCount).toBe(1);
  });

  it("refreshes an early-invalidated shared Codex group once, clears 401 backoff, and guards against repeated early-refresh loops", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const sharedRefreshToken = `rt_early_shared_${randomUUID()}`;
    const rotatedRefreshToken1 = `rt_early_rotated_1_${randomUUID()}`;
    const rotatedRefreshToken2 = `rt_early_rotated_2_${randomUUID()}`;
    const rotatedRefreshToken3 = `rt_early_rotated_3_${randomUUID()}`;
    const sharedAccountId = `acct_early_shared_${randomUUID()}`;
    const healthyAccountId = `acct_early_healthy_${randomUUID()}`;
    const exp7Days = Math.floor((BASE_TIME + 7 * DAY_MS) / 1000);
    const revokedAccessToken = encodeJwt({
      exp: exp7Days,
      jti: "at_early_revoked",
    });
    const still401AccessToken = encodeJwt({
      exp: Math.floor((BASE_TIME + 7 * DAY_MS) / 1000),
      jti: "at_early_still_401",
    });
    const recoveredAccessToken = encodeJwt({
      exp: Math.floor((BASE_TIME + 10 * DAY_MS) / 1000),
      jti: "at_early_recovered",
    });
    const finalAccessToken = encodeJwt({
      exp: Math.floor((BASE_TIME + 12 * DAY_MS) / 1000),
      jti: "at_early_final",
    });
    const healthyAccessToken = encodeJwt({
      exp: exp7Days,
      jti: "at_early_healthy",
    });

    const memberA = {
      orgId: `org_early_a_${randomUUID()}`,
      userId: `user_early_a_${randomUUID()}`,
    };
    const memberB = {
      orgId: `org_early_b_${randomUUID()}`,
      userId: `user_early_b_${randomUUID()}`,
    };
    const memberHealthy = {
      orgId: `org_early_h_${randomUUID()}`,
      userId: `user_early_h_${randomUUID()}`,
    };

    // Connect all three accounts with valid initial usage, all > 24h from expiry.
    await connectCodexMember(app, {
      ...memberA,
      accountId: sharedAccountId,
      email: "early-shared@example.test",
      accessToken: revokedAccessToken,
      refreshToken: sharedRefreshToken,
      expSeconds: exp7Days,
    });
    await connectCodexMember(app, {
      ...memberB,
      accountId: sharedAccountId,
      email: "early-shared@example.test",
      accessToken: revokedAccessToken,
      refreshToken: sharedRefreshToken,
      expSeconds: exp7Days,
    });
    await connectCodexMember(app, {
      ...memberHealthy,
      accountId: healthyAccountId,
      email: "early-healthy@example.test",
      accessToken: healthyAccessToken,
      refreshToken: `rt_early_healthy_${randomUUID()}`,
      expSeconds: exp7Days,
    });

    const refreshCalls: string[] = [];
    const usageTokens: string[] = [];
    let rejectRecoveredToken = false;

    server.use(
      http.post(CODEX_REFRESH_URL, async ({ request }) => {
        const body = (await request.json()) as { refresh_token?: unknown };
        const token = String(body.refresh_token ?? "");
        refreshCalls.push(token);
        if (token === sharedRefreshToken) {
          return HttpResponse.json({
            access_token: still401AccessToken,
            refresh_token: rotatedRefreshToken1,
          });
        }
        if (token === rotatedRefreshToken1) {
          return HttpResponse.json({
            access_token: recoveredAccessToken,
            refresh_token: rotatedRefreshToken2,
          });
        }
        if (token === rotatedRefreshToken2) {
          return HttpResponse.json({
            access_token: finalAccessToken,
            refresh_token: rotatedRefreshToken3,
          });
        }
        return HttpResponse.json({ error: "unexpected" }, { status: 500 });
      }),
      http.get(CODEX_USAGE_URL, ({ request }) => {
        const auth = request.headers.get("authorization") ?? "";
        usageTokens.push(auth);
        if (
          auth === `Bearer ${revokedAccessToken}` ||
          auth === `Bearer ${still401AccessToken}` ||
          (rejectRecoveredToken && auth === `Bearer ${recoveredAccessToken}`)
        ) {
          return HttpResponse.json({ detail: "revoked" }, { status: 401 });
        }
        return HttpResponse.json({
          plan_type: "pro",
          rate_limit: {
            primary_window: {
              used_percent: 15,
              limit_window_seconds: 18_000,
              reset_at: Math.floor((now() + 3 * HOUR_MS) / 1000),
            },
          },
        });
      }),
    );

    // 1. Before any 401, cron is a no-op because every account expires in 7 days.
    const before401 = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(before401.body.checked).toBe(0);

    // 2. Member A observes 401 -> backs off automatic reads and requests early refresh.
    await listCodexProviders(app, memberA);
    await listCodexProviders(app, memberA);
    expect(usageTokens).toStrictEqual([`Bearer ${revokedAccessToken}`]);

    // 3. Hourly cron refreshes the full shared group once (leaving healthy account untouched).
    mockNow(BASE_TIME + HOUR_MS);
    const earlyCron = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(earlyCron.body).toStrictEqual({
      checked: 2,
      groups: 1,
      refreshed: 1,
      updatedAccounts: 2,
      reconnectMarked: 0,
      failedGroups: 0,
    });
    expect(refreshCalls).toStrictEqual([sharedRefreshToken]);

    // 4. Backoff was cleared immediately on member A; both siblings read with the rotated token
    // and both receive 401, but the 24-hour early-refresh guard prevents hourly refresh loops.
    await listCodexProviders(app, memberA);
    await listCodexProviders(app, memberB);
    expect(usageTokens.slice(1)).toStrictEqual([
      `Bearer ${still401AccessToken}`,
      `Bearer ${still401AccessToken}`,
    ]);

    mockNow(BASE_TIME + 2 * HOUR_MS);
    await listCodexProviders(app, { ...memberA, refresh: true });
    await listCodexProviders(app, { ...memberB, refresh: true });
    const guardedCron = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(guardedCron.body).toStrictEqual({
      checked: 0,
      groups: 0,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 0,
      failedGroups: 0,
    });
    expect(refreshCalls).toHaveLength(1);

    // 5. After 24 hours elapse, a 401 re-arms early refresh and the next cron heals the group.
    mockNow(BASE_TIME + 25 * HOUR_MS + 60_000);
    await listCodexProviders(app, memberA);
    const healedCron = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(healedCron.body.refreshed).toBe(1);
    expect(healedCron.body.updatedAccounts).toBe(2);
    expect(refreshCalls).toStrictEqual([
      sharedRefreshToken,
      rotatedRefreshToken1,
    ]);

    const [healedA] = await listCodexProviders(app, memberA);
    const [healedB] = await listCodexProviders(app, memberB);
    expect(healedA?.subscriptionUsage?.fiveHour?.usedPercent).toBe(15);
    expect(healedB?.subscriptionUsage?.fiveHour?.usedPercent).toBe(15);

    // 6. That 200 usage response cleared the 24-hour early-refresh guard, so a new 401
    // within 24 hours immediately re-arms early refresh without waiting another day.
    mockNow(BASE_TIME + 26 * HOUR_MS);
    rejectRecoveredToken = true;
    await listCodexProviders(app, memberA);
    const afterRecovery401Cron = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(afterRecovery401Cron.body.refreshed).toBe(1);
    expect(afterRecovery401Cron.body.updatedAccounts).toBe(2);
    expect(refreshCalls).toStrictEqual([
      sharedRefreshToken,
      rotatedRefreshToken1,
      rotatedRefreshToken2,
    ]);
  });

  it("retries transient 503 on an early-invalidated group and marks every sibling for reconnect on terminal failure", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const sharedRefreshToken = `rt_early_terminal_${randomUUID()}`;
    const sharedAccountId = `acct_early_terminal_${randomUUID()}`;
    const exp7Days = Math.floor((BASE_TIME + 7 * DAY_MS) / 1000);
    const revokedAccessToken = encodeJwt({
      exp: exp7Days,
      jti: "at_early_terminal",
    });

    const memberA = {
      orgId: `org_early_term_a_${randomUUID()}`,
      userId: `user_early_term_a_${randomUUID()}`,
    };
    const memberB = {
      orgId: `org_early_term_b_${randomUUID()}`,
      userId: `user_early_term_b_${randomUUID()}`,
    };

    await connectCodexMember(app, {
      ...memberA,
      accountId: sharedAccountId,
      email: "early-terminal@example.test",
      accessToken: revokedAccessToken,
      refreshToken: sharedRefreshToken,
      expSeconds: exp7Days,
    });
    await connectCodexMember(app, {
      ...memberB,
      accountId: sharedAccountId,
      email: "early-terminal@example.test",
      accessToken: revokedAccessToken,
      refreshToken: sharedRefreshToken,
      expSeconds: exp7Days,
    });

    let refreshAttempts = 0;
    let usageAttempts = 0;
    server.use(
      http.get(CODEX_USAGE_URL, () => {
        usageAttempts += 1;
        return HttpResponse.json({ detail: "revoked" }, { status: 401 });
      }),
      http.post(CODEX_REFRESH_URL, () => {
        refreshAttempts += 1;
        if (refreshAttempts === 1) {
          return HttpResponse.json({ error: "unavailable" }, { status: 503 });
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
    );

    // Member A observes 401 while 7 days from expiry.
    await listCodexProviders(app, memberA);
    expect(usageAttempts).toBe(1);

    // First cron hits transient 503: keeps early-refresh request for retry and leaves reconnect false.
    mockNow(BASE_TIME + HOUR_MS);
    const transientRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(transientRun.body).toStrictEqual({
      checked: 2,
      groups: 1,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 0,
      failedGroups: 1,
    });

    // Second cron retries automatically and hits terminal 401 -> marks both siblings for reconnect.
    mockNow(BASE_TIME + 2 * HOUR_MS);
    const terminalRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(terminalRun.body).toStrictEqual({
      checked: 2,
      groups: 1,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 2,
      failedGroups: 0,
    });
    expect(refreshAttempts).toBe(2);

    const [listedA] = await listCodexProviders(app, memberA);
    const [listedB] = await listCodexProviders(app, memberB);
    expect(listedA).toMatchObject({
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_reused",
    });
    expect(listedB).toMatchObject({
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_reused",
    });
    expect(usageAttempts).toBe(1);

    // Subsequent cron run does not retry marked accounts.
    mockNow(BASE_TIME + 3 * HOUR_MS);
    const settledRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(settledRun.body.checked).toBe(0);
    expect(refreshAttempts).toBe(2);
  });

  it("still runs a scheduled expiry refresh during an active 24-hour early-refresh guard and clears prior auth backoff and guard", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const refreshToken1 = `rt_guard_expiry_1_${randomUUID()}`;
    const refreshToken2 = `rt_guard_expiry_2_${randomUUID()}`;
    const refreshToken3 = `rt_guard_expiry_3_${randomUUID()}`;
    const refreshToken4 = `rt_guard_expiry_4_${randomUUID()}`;
    const accountId = `acct_guard_expiry_${randomUUID()}`;
    const member = {
      orgId: `org_guard_expiry_${randomUUID()}`,
      userId: `user_guard_expiry_${randomUUID()}`,
    };
    const initialToken = encodeJwt({
      exp: Math.floor((BASE_TIME + 7 * DAY_MS) / 1000),
      jti: "at_guard_exp_1",
    });
    // Rotated token expires in 30 hours: outside the 24h horizon at t+1h, inside at t+7h.
    const shortLivedRotatedToken = encodeJwt({
      exp: Math.floor((BASE_TIME + 30 * HOUR_MS) / 1000),
      jti: "at_guard_exp_2",
    });
    const expiryRefreshedToken = encodeJwt({
      exp: Math.floor((BASE_TIME + 10 * DAY_MS) / 1000),
      jti: "at_guard_exp_3",
    });
    const postExpiryEarlyToken = encodeJwt({
      exp: Math.floor((BASE_TIME + 12 * DAY_MS) / 1000),
      jti: "at_guard_exp_4",
    });

    await connectCodexMember(app, {
      ...member,
      accountId,
      email: "guard-expiry@example.test",
      accessToken: initialToken,
      refreshToken: refreshToken1,
      expSeconds: Math.floor((BASE_TIME + 7 * DAY_MS) / 1000),
    });

    const seenUsageTokens: string[] = [];
    const refreshCalls: string[] = [];
    server.use(
      http.get(CODEX_USAGE_URL, ({ request }) => {
        seenUsageTokens.push(request.headers.get("authorization") ?? "");
        return HttpResponse.json({ detail: "revoked" }, { status: 401 });
      }),
      http.post(CODEX_REFRESH_URL, async ({ request }) => {
        const body = (await request.json()) as { refresh_token?: unknown };
        const token = String(body.refresh_token ?? "");
        refreshCalls.push(token);
        if (token === refreshToken1) {
          return HttpResponse.json({
            access_token: shortLivedRotatedToken,
            refresh_token: refreshToken2,
          });
        }
        if (token === refreshToken2) {
          return HttpResponse.json({
            access_token: expiryRefreshedToken,
            refresh_token: refreshToken3,
          });
        }
        return HttpResponse.json({
          access_token: postExpiryEarlyToken,
          refresh_token: refreshToken4,
        });
      }),
    );

    // Trigger early refresh -> arms 24h guard at t + 1h (until t + 25h).
    await listCodexProviders(app, member);
    mockNow(BASE_TIME + HOUR_MS);
    const earlyRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(earlyRun.body.refreshed).toBe(1);

    // At t + 2h (exp is 28h away > 24h), even after another 401, guard suppresses early refresh.
    mockNow(BASE_TIME + 2 * HOUR_MS);
    await listCodexProviders(app, member);
    const suppressedRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(suppressedRun.body.refreshed).toBe(0);

    // At t + 6h30m, arm a fresh 60-minute auth backoff (until t + 7h30m) while the 24h guard is still active.
    mockNow(BASE_TIME + 6 * HOUR_MS + 30 * 60_000);
    await listCodexProviders(app, member);

    // At t + 7h (exp is 23h away <= 24h), normal expiry refresh still runs despite the 24h guard.
    mockNow(BASE_TIME + 7 * HOUR_MS);
    const expiryRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(expiryRun.body.refreshed).toBe(1);
    expect(refreshCalls).toStrictEqual([refreshToken1, refreshToken2]);

    // Normal expiry refresh cleared both the active 60m auth backoff and the 24h early-refresh guard:
    // an immediate automatic read probes with the rotated token, and its 401 re-arms early refresh right away.
    mockNow(BASE_TIME + 7 * HOUR_MS + 10_000);
    await listCodexProviders(app, member);
    expect(seenUsageTokens).toStrictEqual([
      `Bearer ${initialToken}`,
      `Bearer ${shortLivedRotatedToken}`,
      `Bearer ${shortLivedRotatedToken}`,
      `Bearer ${expiryRefreshedToken}`,
    ]);

    mockNow(BASE_TIME + 8 * HOUR_MS);
    const postExpiryEarlyRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(postExpiryEarlyRun.body.refreshed).toBe(1);
    expect(refreshCalls).toStrictEqual([
      refreshToken1,
      refreshToken2,
      refreshToken3,
    ]);
  });

  it("marks an early-invalidated account for reconnect when its stored refresh token is blank", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const accountId = `acct_blank_rt_${randomUUID()}`;
    const member = {
      orgId: `org_blank_rt_${randomUUID()}`,
      userId: `user_blank_rt_${randomUUID()}`,
    };
    const exp7Days = Math.floor((BASE_TIME + 7 * DAY_MS) / 1000);
    const revokedAccessToken = encodeJwt({
      exp: exp7Days,
      jti: "at_blank_rt",
    });

    await connectCodexMember(app, {
      ...member,
      accountId,
      email: "blank-rt@example.test",
      accessToken: revokedAccessToken,
      refreshToken: "   ",
      expSeconds: exp7Days,
    });

    let refreshAttempts = 0;
    server.use(
      http.get(CODEX_USAGE_URL, () => {
        return HttpResponse.json({ detail: "revoked" }, { status: 401 });
      }),
      http.post(CODEX_REFRESH_URL, () => {
        refreshAttempts += 1;
        return HttpResponse.json({ error: "unexpected" }, { status: 500 });
      }),
    );

    // Observe 401 while token expiry is 7 days away to arm early refresh.
    await listCodexProviders(app, member);

    mockNow(BASE_TIME + HOUR_MS);
    const cronRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(cronRun.body).toStrictEqual({
      checked: 1,
      groups: 0,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 1,
      failedGroups: 0,
    });
    expect(refreshAttempts).toBe(0);

    const [listed] = await listCodexProviders(app, member);
    expect(listed).toMatchObject({
      needsReconnect: true,
      lastRefreshErrorCode: null,
    });

    mockNow(BASE_TIME + 2 * HOUR_MS);
    const settledRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(settledRun.body.checked).toBe(0);
    expect(refreshAttempts).toBe(0);
  });

  it("clears the 60-second reset-credit expiry 401 cooldown immediately after cron rotates the access token", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const accountId = `acct_expiry_cron_rot_${randomUUID()}`;
    const member = {
      orgId: `org_expiry_cron_rot_${randomUUID()}`,
      userId: `user_expiry_cron_rot_${randomUUID()}`,
    };
    const exp7Days = Math.floor((BASE_TIME + 7 * DAY_MS) / 1000);
    const oldAccessToken = encodeJwt({
      exp: exp7Days,
      jti: "at_expiry_cron_old",
    });
    const newAccessToken = encodeJwt({
      exp: Math.floor((BASE_TIME + 10 * DAY_MS) / 1000),
      jti: "at_expiry_cron_new",
    });
    const refreshToken1 = `rt_expiry_cron_1_${randomUUID()}`;
    const refreshToken2 = `rt_expiry_cron_2_${randomUUID()}`;
    const initialExpiry = new Date(BASE_TIME + 4 * HOUR_MS).toISOString();
    const recoveredExpiry = new Date(BASE_TIME + 8 * HOUR_MS).toISOString();

    let oldUsageMode: "quota" | "metadata_only" | "401" = "quota";
    let rejectOldResetCredits = false;
    const usageTokens: string[] = [];
    const resetCreditTokens: string[] = [];

    server.use(
      http.get(CODEX_USAGE_URL, ({ request }) => {
        const auth = request.headers.get("authorization") ?? "";
        usageTokens.push(auth);
        if (auth === `Bearer ${oldAccessToken}` && oldUsageMode === "401") {
          return HttpResponse.json({ detail: "revoked" }, { status: 401 });
        }
        if (
          auth === `Bearer ${oldAccessToken}` &&
          oldUsageMode === "metadata_only"
        ) {
          return HttpResponse.json({
            plan_type: "pro",
            rate_limit_reset_credits: { available_count: 2 },
          });
        }
        if (auth === `Bearer ${newAccessToken}`) {
          return HttpResponse.json({
            plan_type: "pro",
            rate_limit: {
              primary_window: {
                used_percent: 25,
                limit_window_seconds: 18_000,
                reset_at: Math.floor((now() + 3 * HOUR_MS) / 1000),
              },
            },
            rate_limit_reset_credits: { available_count: 3 },
          });
        }
        return HttpResponse.json({
          plan_type: "pro",
          rate_limit: {
            primary_window: {
              used_percent: 10,
              limit_window_seconds: 18_000,
              reset_at: Math.floor((now() + 3 * HOUR_MS) / 1000),
            },
          },
          rate_limit_reset_credits: { available_count: 2 },
        });
      }),
      http.get(CODEX_RESET_CREDITS_URL, ({ request }) => {
        const auth = request.headers.get("authorization") ?? "";
        resetCreditTokens.push(auth);
        if (auth === `Bearer ${oldAccessToken}` && rejectOldResetCredits) {
          return HttpResponse.json({ detail: "unauthorized" }, { status: 401 });
        }
        if (auth === `Bearer ${newAccessToken}`) {
          return HttpResponse.json({
            credits: [{ status: "available", expires_at: recoveredExpiry }],
          });
        }
        return HttpResponse.json({
          credits: [{ status: "available", expires_at: initialExpiry }],
        });
      }),
      http.post(CODEX_REFRESH_URL, async ({ request }) => {
        const body = (await request.json()) as { refresh_token?: unknown };
        expect(body.refresh_token).toBe(refreshToken1);
        return HttpResponse.json({
          access_token: newAccessToken,
          refresh_token: refreshToken2,
        });
      }),
    );

    await connectCodexMember(app, {
      ...member,
      accountId,
      email: "expiry-cron-rot@example.test",
      accessToken: oldAccessToken,
      refreshToken: refreshToken1,
      expSeconds: exp7Days,
    });
    const [initial] = await listCodexProviders(app, member);
    expect(initial).toMatchObject({
      subscriptionUsage: { fiveHour: { usedPercent: 10 } },
      subscriptionResetCredits: 2,
      subscriptionResetCreditsNextExpiresAt: initialExpiry,
    });

    // After the 5-minute TTL expires, reset-credit details returns 401 and arms its 60-second cooldown
    // without refreshing quota freshness (metadata-only usage response).
    mockNow(BASE_TIME + 10 * 60_000);
    oldUsageMode = "metadata_only";
    rejectOldResetCredits = true;
    usageTokens.length = 0;
    resetCreditTokens.length = 0;

    const [expiryRejected] = await listCodexProviders(app, member);
    expect(expiryRejected).toMatchObject({
      needsReconnect: false,
      subscriptionResetCredits: 2,
      subscriptionResetCreditsNextExpiresAt: null,
    });
    expect(usageTokens).toStrictEqual([`Bearer ${oldAccessToken}`]);
    expect(resetCreditTokens).toStrictEqual([`Bearer ${oldAccessToken}`]);

    // Within 60s on the same credential, automatic list hits /wham/usage 401 (arming 60m usage backoff
    // and early refresh), while /wham/rate-limit-reset-credits stays suppressed by its 60-second cooldown.
    mockNow(BASE_TIME + 10 * 60_000 + 5000);
    oldUsageMode = "401";
    const [usageRejected] = await listCodexProviders(app, member);
    expect(usageRejected).toMatchObject({
      needsReconnect: false,
      subscriptionUsage: null,
      subscriptionResetCreditsNextExpiresAt: null,
    });
    expect(usageTokens).toStrictEqual([
      `Bearer ${oldAccessToken}`,
      `Bearer ${oldAccessToken}`,
    ]);
    expect(resetCreditTokens).toStrictEqual([`Bearer ${oldAccessToken}`]);

    // Cron rotates the token without reconnect while both cooldowns are still active.
    mockNow(BASE_TIME + 10 * 60_000 + 10_000);
    const rotated = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(rotated.body).toStrictEqual({
      checked: 1,
      groups: 1,
      refreshed: 1,
      updatedAccounts: 1,
      reconnectMarked: 0,
      failedGroups: 0,
    });

    // Still within 60s of the 401, an automatic list read immediately recovers both usage and reset-credit expiry.
    mockNow(BASE_TIME + 10 * 60_000 + 15_000);
    const [recovered] = await listCodexProviders(app, member);
    expect(recovered).toMatchObject({
      needsReconnect: false,
      subscriptionUsage: { fiveHour: { usedPercent: 25 } },
      subscriptionResetCredits: 3,
      subscriptionResetCreditsNextExpiresAt: recoveredExpiry,
    });
    expect(usageTokens).toStrictEqual([
      `Bearer ${oldAccessToken}`,
      `Bearer ${oldAccessToken}`,
      `Bearer ${newAccessToken}`,
    ]);
    expect(resetCreditTokens).toStrictEqual([
      `Bearer ${oldAccessToken}`,
      `Bearer ${newAccessToken}`,
    ]);
  });
});
