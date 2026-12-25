import { randomUUID } from "node:crypto";
import { HttpResponse } from "msw";
import { cronRefreshCodexTokensContract } from "@okouai/api-contracts/contracts/cron";
import { webhookSubscriptionUsageContract } from "@okouai/api-contracts/contracts/webhooks";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import {
  getSecretKmsClient,
  setSecretKmsClientForTests,
} from "../../../lib/secret-kms-client";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { webhooksSubscriptionUsageRoutes } from "../webhooks-subscription-usage";
import { makeCodexAuthJson } from "./helpers/api-bdd-auth-device";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { codexRefreshHandler } from "./helpers/codex-refresh";
import { createCodexRefreshFixture } from "./helpers/codex-refresh-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";

const context = testContext();
const {
  HOUR_MS,
  DAY_MS,
  BASE_TIME,
  routes,
  encodeJwt,
  connectCodexMember,
  listCodexProviders,
} = createCodexRefreshFixture(context);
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
    const app = setupApp({ context, routes });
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

    const refreshCalls: { clientId: unknown; refreshToken: string }[] = [];
    server.use(
      codexRefreshHandler(
        [
          sharedRefreshToken,
          rotatedRefreshToken,
          secondRotatedRefreshToken,
          freshRefreshToken,
        ],
        (refreshToken, clientId) => {
          refreshCalls.push({ clientId, refreshToken });
          if (refreshToken === sharedRefreshToken) {
            // Omit expires_in to verify JWT exp fallback sets the 10-day expiry.
            return HttpResponse.json({
              access_token: rotatedAccessToken,
              refresh_token: rotatedRefreshToken,
            });
          }
          if (refreshToken === rotatedRefreshToken) {
            return HttpResponse.json({
              access_token: secondRotatedAccessToken,
              refresh_token: secondRotatedRefreshToken,
              expires_in: 10 * 24 * 3600,
            });
          }
          return HttpResponse.json({ error: "unexpected" }, { status: 503 });
        },
      ),
    );

    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toStrictEqual([
      { clientId: "codex-client-id", refreshToken: sharedRefreshToken },
    ]);

    // Running again immediately is a no-op because JWT exp extended expiry to +10d.
    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toHaveLength(1);

    // Advance to 9.5 days: the shared group enters the 24h window again and
    // refreshes once using the rotated refresh token.
    mockNow(BASE_TIME + 9 * DAY_MS + 12 * HOUR_MS);
    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toHaveLength(2);
    expect(refreshCalls[1]).toStrictEqual({
      clientId: "codex-client-id",
      refreshToken: rotatedRefreshToken,
    });
  });

  it("marks every account in a shared refresh_token group for reconnect on terminal 401", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = setupApp({ context, routes });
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
      codexRefreshHandler([revokedRefreshToken], () => {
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

    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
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
    const app = setupApp({ context, routes });
    const cronClient = app(cronRefreshCodexTokensContract);

    const expSoonSeconds = Math.floor((now() + 2 * HOUR_MS) / 1000);
    const member = {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
    };
    const refreshToken = `rt_transient_${randomUUID()}`;
    const accountId = await connectCodexMember(app, {
      ...member,
      accountId: `acct_transient_${randomUUID()}`,
      email: "transient@example.test",
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_transient" }),
      refreshToken,
      expSeconds: expSoonSeconds,
    });

    let refreshAttempts = 0;
    server.use(
      codexRefreshHandler([refreshToken], () => {
        refreshAttempts += 1;
        return HttpResponse.json(
          { error: "upstream unavailable" },
          { status: 503 },
        );
      }),
    );

    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );

    expect(refreshAttempts).toBe(1);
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
    const app = setupApp({ context, routes });
    const cronClient = app(cronRefreshCodexTokensContract);

    const expSoonSeconds = Math.floor((now() + 2 * HOUR_MS) / 1000);
    const member = {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
    };
    const refreshToken = `rt_invalid_val_${randomUUID()}`;
    const accountId = await connectCodexMember(app, {
      ...member,
      accountId: `acct_invalid_validation_${randomUUID()}`,
      email: "invalid-validation@example.test",
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_invalid_val" }),
      refreshToken,
      expSeconds: expSoonSeconds,
    });

    let refreshCount = 0;
    server.use(
      codexRefreshHandler([refreshToken], () => {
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

    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(refreshCount).toBe(1);

    const [listed] = await listCodexProviders(app, member);
    expect(listed).toMatchObject({
      id: accountId,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_invalidated",
    });

    // Subsequent hourly cron runs must not retry an account already marked for reconnect.
    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(refreshCount).toBe(1);
  });

  it("scopes sibling loading to due account identities without decrypting unrelated non-due bindings", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);

    const previousKms = getSecretKmsClient();
    const unrelatedDataKeys = new Set<string>();
    const decryptedDuringCron = new Set<string>();
    let trackUnrelatedKeys = false;
    let trackCronDecrypts = false;
    const dataKeyPlaintext = Buffer.from(
      "0123456789abcdef0123456789abcdef",
      "utf8",
    );
    useSecretKmsProbe(
      (request, callNumber) => {
        const encryptedKeyLabel = `kms-key-${callNumber}-${randomUUID()}`;
        if (trackUnrelatedKeys) {
          unrelatedDataKeys.add(encryptedKeyLabel);
        }
        return Promise.resolve({
          keyId: request.keyId,
          plaintext: dataKeyPlaintext,
          encryptedDataKey: Buffer.from(encryptedKeyLabel, "utf8"),
        });
      },
      (request) => {
        if (trackCronDecrypts) {
          decryptedDuringCron.add(
            Buffer.from(request.ciphertext).toString("utf8"),
          );
        }
        return Promise.resolve(dataKeyPlaintext);
      },
    );
    onTestFinished(() => {
      setSecretKmsClientForTests(previousKms);
    });

    const app = setupApp({ context, routes });
    const cronClient = app(cronRefreshCodexTokensContract);

    const sharedRefreshToken = `rt_scoped_shared_${randomUUID()}`;
    const rotatedRefreshToken = `rt_scoped_rotated_${randomUUID()}`;
    const unrelatedRefreshToken = `rt_scoped_unrelated_${randomUUID()}`;
    const sharedAccountId = `acct_scoped_shared_${randomUUID()}`;
    const unrelatedAccountId = `acct_scoped_unrelated_${randomUUID()}`;
    const sharedEmail = `scoped-shared-${randomUUID()}@example.test`;
    const unrelatedEmail = `scoped-unrelated-${randomUUID()}@example.test`;

    const expSoonSeconds = Math.floor((BASE_TIME + 2 * HOUR_MS) / 1000);
    const expLaterSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);
    const expFarSeconds = Math.floor((BASE_TIME + 30 * DAY_MS) / 1000);
    const rotatedExpSeconds = Math.floor((BASE_TIME + 10 * DAY_MS) / 1000);

    await connectCodexMember(app, {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
      accountId: sharedAccountId,
      email: sharedEmail,
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_scoped_due" }),
      refreshToken: sharedRefreshToken,
      expSeconds: expSoonSeconds,
    });
    await connectCodexMember(app, {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
      accountId: sharedAccountId,
      email: sharedEmail,
      accessToken: encodeJwt({
        exp: expLaterSeconds,
        jti: "at_scoped_sibling",
      }),
      refreshToken: sharedRefreshToken,
      expSeconds: expLaterSeconds,
    });

    trackUnrelatedKeys = true;
    await connectCodexMember(app, {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
      accountId: unrelatedAccountId,
      email: unrelatedEmail,
      accessToken: encodeJwt({
        exp: expFarSeconds,
        jti: "at_scoped_unrelated",
      }),
      refreshToken: unrelatedRefreshToken,
      expSeconds: expFarSeconds,
    });
    trackUnrelatedKeys = false;
    expect(unrelatedDataKeys.size).toBeGreaterThan(0);

    const refreshedTokens: string[] = [];
    server.use(
      codexRefreshHandler(
        [sharedRefreshToken, rotatedRefreshToken, unrelatedRefreshToken],
        (refreshToken) => {
          refreshedTokens.push(refreshToken);
          return HttpResponse.json({
            access_token: encodeJwt({
              exp: rotatedExpSeconds,
              jti: `at_scoped_rot_${randomUUID()}`,
            }),
            refresh_token: rotatedRefreshToken,
          });
        },
      ),
    );

    trackCronDecrypts = true;
    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    trackCronDecrypts = false;

    expect(refreshedTokens).toStrictEqual([sharedRefreshToken]);
    for (const unrelatedKey of unrelatedDataKeys) {
      expect(decryptedDuringCron).not.toContain(unrelatedKey);
    }

    // Both siblings rotated together: advancing to +9.5d refreshes the group
    // once with the rotated refresh token.
    mockNow(BASE_TIME + 9 * DAY_MS + 12 * HOUR_MS);
    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(refreshedTokens).toStrictEqual([
      sharedRefreshToken,
      rotatedRefreshToken,
    ]);
  });

  it("refreshes bindings with cleared token_expires_at ahead of dated due bindings", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);

    const app = setupApp({ context, routes });
    const cronClient = app(cronRefreshCodexTokensContract);
    const datedRefreshToken = `rt_order_dated_${randomUUID()}`;
    const nullExpiryRefreshToken = `rt_order_null_${randomUUID()}`;
    const expSoonSeconds = Math.floor((BASE_TIME + 2 * HOUR_MS) / 1000);
    const expFarSeconds = Math.floor((BASE_TIME + 10 * DAY_MS) / 1000);
    const rotatedExpSeconds = Math.floor((BASE_TIME + 12 * DAY_MS) / 1000);

    await connectCodexMember(app, {
      orgId: `org_${randomUUID()}`,
      userId: `user_${randomUUID()}`,
      accountId: `acct_order_dated_${randomUUID()}`,
      email: `order-dated-${randomUUID()}@example.test`,
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_order_dated" }),
      refreshToken: datedRefreshToken,
      expSeconds: expSoonSeconds,
    });

    const nullOwner = await publicChatActor(context, {
      stripeTransport: "http",
      skipPersonalModel: true,
      clockTime: () => {
        return now();
      },
    });
    const runs = createRunsApi(context);
    const { providerId: nullAccountId } =
      await runs.createPersonalModelProvider(nullOwner.actor, {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({
            accountId: `acct_order_null_${randomUUID()}`,
            email: `order-null-${randomUUID()}@example.test`,
            accessToken: encodeJwt({
              exp: expFarSeconds,
              jti: "at_order_null",
            }),
            refreshToken: nullExpiryRefreshToken,
            accessTokenExpiresAt: expFarSeconds,
            idTokenExpiresAt: expFarSeconds,
          }),
        },
      });
    const { runId } = await nullOwner.sendChatRun(nullOwner.actor, {
      model: "gpt-6-sol",
      prompt: "Clear token_expires_at via codex_usage 401",
    });
    const execution = await nullOwner.executionInput(runId);

    // Public codex_usage 401 clears token_expires_at to NULL on this binding.
    const usageApp = setupApp({
      context,
      routes: webhooksSubscriptionUsageRoutes,
    });
    const usageRejected = await accept(
      usageApp(webhookSubscriptionUsageContract).publish({
        headers: { authorization: `Bearer ${execution.firewallToken}` },
        body: {
          accountId: nullAccountId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 401,
        },
      }),
      [200],
    );
    expect(usageRejected.body).toStrictEqual({ status: "auth_rejected" });

    const observedOrder: string[] = [];
    server.use(
      codexRefreshHandler(
        [nullExpiryRefreshToken, datedRefreshToken],
        (refreshToken) => {
          observedOrder.push(refreshToken);
          return HttpResponse.json({
            access_token: encodeJwt({
              exp: rotatedExpSeconds,
              jti: `at_order_rot_${randomUUID()}`,
            }),
            refresh_token: `rt_order_rot_${randomUUID()}`,
          });
        },
      ),
    );

    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );

    expect(observedOrder).toStrictEqual([
      nullExpiryRefreshToken,
      datedRefreshToken,
    ]);
  });

  it("heals reconnect-marked siblings sharing a due refresh token without retrying unrelated revoked siblings", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);

    const app = setupApp({ context, routes });
    const cronClient = app(cronRefreshCodexTokensContract);

    const sharedAccountId = `acct_cron_heal_${randomUUID()}`;
    const sharedEmail = `cron-heal-${randomUUID()}@example.test`;
    const sharedRefreshToken = `rt_cron_heal_1_${randomUUID()}`;
    const rotatedRefreshToken = `rt_cron_heal_2_${randomUUID()}`;
    const deadRefreshToken = `rt_cron_dead_${randomUUID()}`;
    const expSoonSeconds = Math.floor((BASE_TIME + 2 * HOUR_MS) / 1000);
    const rotatedExpSeconds = Math.floor((BASE_TIME + 10 * DAY_MS) / 1000);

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

    const idB = await connectCodexMember(app, {
      ...memberB,
      accountId: sharedAccountId,
      email: sharedEmail,
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_cron_heal_b" }),
      refreshToken: sharedRefreshToken,
      expSeconds: expSoonSeconds,
    });
    const idC = await connectCodexMember(app, {
      ...memberC,
      accountId: sharedAccountId,
      email: sharedEmail,
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_cron_dead_c" }),
      refreshToken: deadRefreshToken,
      expSeconds: expSoonSeconds,
    });

    // Mark both B (same refresh token) and C (different revoked refresh token)
    // as needsReconnect before A becomes due.
    server.use(
      codexRefreshHandler(
        [sharedRefreshToken, deadRefreshToken],
        (refreshToken) => {
          return HttpResponse.json(
            {
              error: {
                code:
                  refreshToken === sharedRefreshToken
                    ? "refresh_token_reused"
                    : "refresh_token_expired",
                message: "Refresh token rejected",
              },
            },
            { status: 401 },
          );
        },
      ),
    );
    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    const [markedB] = await listCodexProviders(app, memberB);
    const [markedC] = await listCodexProviders(app, memberC);
    expect(markedB).toMatchObject({
      id: idB,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_reused",
    });
    expect(markedC).toMatchObject({
      id: idC,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_expired",
    });

    const idA = await connectCodexMember(app, {
      ...memberA,
      accountId: sharedAccountId,
      email: sharedEmail,
      accessToken: encodeJwt({ exp: expSoonSeconds, jti: "at_cron_heal_a" }),
      refreshToken: sharedRefreshToken,
      expSeconds: expSoonSeconds,
    });

    const refreshCalls: string[] = [];
    server.use(
      codexRefreshHandler(
        [sharedRefreshToken, rotatedRefreshToken, deadRefreshToken],
        (refreshToken) => {
          refreshCalls.push(refreshToken);
          return HttpResponse.json({
            access_token: encodeJwt({
              exp: rotatedExpSeconds,
              jti: `at_cron_healed_${randomUUID()}`,
            }),
            refresh_token: rotatedRefreshToken,
          });
        },
      ),
    );

    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toStrictEqual([sharedRefreshToken]);

    const [healedA] = await listCodexProviders(app, memberA);
    const [healedB] = await listCodexProviders(app, memberB);
    const [stillDeadC] = await listCodexProviders(app, memberC);
    expect(healedA).toMatchObject({
      id: idA,
      needsReconnect: false,
      lastRefreshErrorCode: null,
    });
    expect(healedB).toMatchObject({
      id: idB,
      needsReconnect: false,
      lastRefreshErrorCode: null,
    });
    expect(stillDeadC).toMatchObject({
      id: idC,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_expired",
    });

    // Running immediately is a no-op because both A and B now expire at +10d.
    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toStrictEqual([sharedRefreshToken]);

    // Advancing to +9.5d rotates the healed group once with the new refresh token.
    mockNow(BASE_TIME + 9 * DAY_MS + 12 * HOUR_MS);
    await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(refreshCalls).toStrictEqual([
      sharedRefreshToken,
      rotatedRefreshToken,
    ]);
  });
});
