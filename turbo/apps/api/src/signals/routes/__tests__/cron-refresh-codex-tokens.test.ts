import { randomUUID } from "node:crypto";
import { HttpResponse } from "msw";
import { cronRefreshCodexTokensContract } from "@okouai/api-contracts/contracts/cron";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { codexRefreshHandler } from "./helpers/codex-refresh";
import { createCodexRefreshFixture } from "./helpers/codex-refresh-fixture";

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
});
