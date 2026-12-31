import { randomUUID } from "node:crypto";

import { cronRefreshCodexTokensContract } from "@okouai/api-contracts/contracts/cron";
import { decodeProtectedHeader, jwtVerify } from "jose";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { cronRefreshCodexTokensRoutes } from "../cron-refresh-codex-tokens";
import { codexRefreshHandler } from "./helpers/codex-refresh";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockClaudeCodeTokenEndpoint,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";

const context = testContext();
const api = createAuthDeviceApiActions(context);
const support = createAuthDeviceSupportApi(context);

function newUser(
  overrides: Partial<Pick<ApiTestUser, "orgId" | "orgRole">> = {},
): ApiTestUser {
  const userId = `user_${randomUUID()}`;
  return {
    userId,
    orgId:
      overrides.orgId === undefined ? `org_${randomUUID()}` : overrides.orgId,
    orgRole: overrides.orgRole ?? "org:admin",
    email: `${userId}@example.test`,
  };
}

function stateOf(browserUrl: string): string {
  return new URL(browserUrl).searchParams.get("state") ?? "";
}

async function connectCodex(
  user: ApiTestUser,
  account: {
    readonly accountId: string;
    readonly workspaceName: string;
    readonly accessTokenExpiresAt?: number;
    readonly refreshedAccessTokenExpiresAt?: number;
  },
  mutation: {
    readonly mode: "add" | "reconnect";
    readonly modelProviderId?: string;
  } = { mode: "add" },
) {
  const openai = mockCodexDeviceAuthProvider({
    ...account,
    refreshToken: `rt_${account.accountId}_synthetic_high_entropy`,
  });
  const started = await api.requestCodexStart(
    user,
    "personal",
    [200],
    mutation,
  );
  if (started.status !== 200) {
    throw new Error("Expected a started Codex sign-in");
  }
  const completed = await api.requestCodexComplete(
    user,
    started.body.sessionToken,
    [200],
  );
  if (!("status" in completed.body) || completed.body.status !== "complete") {
    throw new Error("Expected a completed Codex sign-in");
  }
  return { ...completed.body, openai };
}

async function codexAccounts(
  user: ApiTestUser,
  options?: { readonly refresh?: boolean },
) {
  const listed = await support.listPersonalModelProviders(user, [200], options);
  if (listed.status !== 200) {
    throw new Error("Expected the provider list");
  }
  return listed.body.modelProviders.filter((provider) => {
    return provider.type === "codex-oauth-token";
  });
}

describe("AUTH-02: CLI device authorization", () => {
  it("auth-device.bdd-001 signs the CLI in after the user approves its code", async () => {
    const user = newUser();
    const device = await api.startCliDevice();
    expect(device.device_code).toMatch(/^[A-Z0-9]{4}-[A-Z0-9]{4}$/);
    expect(device.user_code).toBe(device.device_code);
    expect(device.verification_path).toBe("/cli-auth");
    expect(device.expires_in).toBe(900);
    expect(device.interval).toBe(5);

    const pending = await api.requestCliToken(device.device_code, [202]);
    expect(pending.body).toMatchObject({ error: "authorization_pending" });

    const approved = await api.requestCliApproval(
      user,
      { device_code: `  ${device.user_code.toLowerCase()}  ` },
      [200],
    );
    expect(approved.body).toStrictEqual({ success: true });

    const issued = await api.requestCliToken(device.device_code, [200]);
    if (issued.status !== 200) {
      throw new Error("Expected an issued CLI token");
    }
    expect(issued.body.token_type).toBe("Bearer");
    expect(issued.body.access_token).toMatch(/^vm0_pat_/);

    const me = await api.readMeWithBearer(
      issued.body.access_token,
      user,
      [200],
    );
    expect(me.body).toStrictEqual({
      userId: user.userId,
      email: user.email,
      orgId: user.orgId,
    });

    const reused = await api.requestCliToken(device.device_code, [400]);
    expect(reused.body).toMatchObject({ error: "invalid_request" });
  });

  it("auth-device.bdd-002 reports bad CLI device requests to the caller", async () => {
    const user = newUser();
    const empty = await api.requestCliToken("", [400]);
    expect(empty.body).toMatchObject({ error: "invalid_request" });
    expect(JSON.stringify(empty.body)).toContain("device_code is required");

    const unknown = await api.requestCliApproval(
      user,
      { device_code: "ABCD-EFGH" },
      [400],
    );
    expect(unknown.body).toMatchObject({
      success: false,
      error: "Invalid or expired device code",
    });

    const anonymous = await api.requestCliApproval(
      null,
      { device_code: "ABCD-EFGH" },
      [401],
    );
    expect(JSON.stringify(anonymous.body)).toContain("UNAUTHORIZED");
  });
});

describe("AUTH-02: platform realtime token", () => {
  it("auth-device.bdd-005 issues a fresh signed request when the client renews its token", async () => {
    const user = newUser();
    const issuedAt = now();
    mockNow(issuedAt);
    const signed = (nonce: string) => {
      return {
        keyName: "app.key",
        ttl: 3_600_000,
        timestamp: issuedAt,
        capability: JSON.stringify({ [`user:${user.userId}`]: ["subscribe"] }),
        clientId: user.userId,
        nonce,
        mac: `mac-${nonce}`,
      };
    };
    context.mocks.ably.createTokenRequest
      .mockResolvedValueOnce(signed("nonce-first"))
      .mockResolvedValueOnce(signed("nonce-renewed"));

    const first = await api.requestPlatformRealtimeToken(user, [200]);
    const renewed = await api.requestPlatformRealtimeToken(user, [200]);
    expect(first.body).toStrictEqual(signed("nonce-first"));
    expect(renewed.body).toStrictEqual(signed("nonce-renewed"));
    expect(context.mocks.ably.createTokenRequest).toHaveBeenLastCalledWith(
      expect.objectContaining({ timestamp: issuedAt, clientId: user.userId }),
    );
  });

  it("pf-382 issues signed local Ably JWTs for org and user scopes and rejects unauthenticated or malformed keys", async () => {
    mockEnv("ENV", "production");
    const unauthenticated = await api.requestPlatformRealtimeJwt(null, [401]);
    expect(unauthenticated.headers.get("cache-control")).toBe(
      "private, no-store",
    );
    expect(JSON.stringify(unauthenticated.body)).toContain("UNAUTHORIZED");

    const issuedAtSec = 1_800_000_000;
    mockNow(issuedAtSec * 1000 + 450);
    const orgUser = { ...newUser(), orgId: `org_${randomUUID()}` };
    const [expectedKeyName, expectedSecret] = env("ABLY_API_KEY").split(":");
    const secretBytes = new TextEncoder().encode(expectedSecret);

    const orgJwt = await api.requestPlatformRealtimeJwt(orgUser, [200]);
    if (orgJwt.status !== 200) {
      throw new Error("Expected org-scoped realtime JWT");
    }
    expect(orgJwt.headers.get("cache-control")).toBe("private, no-store");
    expect(context.mocks.ably.createTokenRequest).not.toHaveBeenCalled();
    expect(decodeProtectedHeader(orgJwt.body.token)).toStrictEqual({
      typ: "JWT",
      alg: "HS256",
      kid: expectedKeyName,
    });
    const verifiedOrg = await jwtVerify(orgJwt.body.token, secretBytes, {
      algorithms: ["HS256"],
      currentDate: new Date(issuedAtSec * 1000),
    });
    expect(verifiedOrg.payload.iat).toBe(issuedAtSec);
    expect(verifiedOrg.payload.exp).toBe(issuedAtSec + 3600);
    expect(verifiedOrg.payload["x-ably-clientId"]).toBe(orgUser.userId);
    expect(
      JSON.parse(String(verifiedOrg.payload["x-ably-capability"])),
    ).toStrictEqual({
      "service-status": ["subscribe"],
      [`user:${orgUser.userId}`]: ["subscribe"],
      [`user-org:${orgUser.userId}:${orgUser.orgId}`]: ["subscribe"],
      [`user-org:${orgUser.userId}:${orgUser.orgId}:member`]: ["subscribe"],
      [`user-org-foreground:${orgUser.userId}:${orgUser.orgId}`]: ["presence"],
      [`org:${orgUser.orgId}`]: ["subscribe"],
      [`run-output:${orgUser.userId}:${orgUser.orgId}:*`]: ["subscribe"],
      [`computer-use-host:${orgUser.userId}:${orgUser.orgId}:*`]: ["subscribe"],
    });

    const personalUser = newUser({ orgId: null });
    const personalJwt = await api.requestPlatformRealtimeJwt(
      personalUser,
      [200],
    );
    if (personalJwt.status !== 200) {
      throw new Error("Expected personal realtime JWT");
    }
    const verifiedPersonal = await jwtVerify(
      personalJwt.body.token,
      secretBytes,
      {
        algorithms: ["HS256"],
        currentDate: new Date(issuedAtSec * 1000),
      },
    );
    expect(
      JSON.parse(String(verifiedPersonal.payload["x-ably-capability"])),
    ).toStrictEqual({
      [`user:${personalUser.userId}`]: ["subscribe"],
    });

    mockNow((issuedAtSec + 3000) * 1000);
    const renewedJwt = await api.requestPlatformRealtimeJwt(
      personalUser,
      [200],
    );
    if (renewedJwt.status !== 200) {
      throw new Error("Expected renewed realtime JWT");
    }
    expect(renewedJwt.body.token).not.toBe(personalJwt.body.token);

    mockEnv("ABLY_API_KEY", "malformed-key-without-colon");
    const malformed = await api.requestPlatformRealtimeJwt(orgUser, [500]);
    expect(malformed.body).toStrictEqual({ error: "Internal server error" });
  });
});

function codexRegionDenied() {
  return HttpResponse.json(
    {
      error: {
        code: "unsupported_country_region_territory",
        message: "Country, region, or territory not supported",
        param: null,
        type: "request_forbidden",
      },
    },
    { status: 403 },
  );
}

describe("MODEL-PROVIDER: device auth boundaries", () => {
  it("auth-device.bdd-024 explains a regional restriction before issuing a Codex code", async () => {
    server.use(
      http.post(
        "https://auth.openai.com/api/accounts/deviceauth/usercode",
        codexRegionDenied,
      ),
    );
    const result = await api.requestCodexStart(newUser(), "personal", [400]);
    expect(result.body).toStrictEqual({
      error: {
        code: "CODEX_UNSUPPORTED_REGION",
        message: "This subscription is unavailable in your current region.",
      },
    });
  });

  it.each([
    "https://auth.openai.com/api/accounts/deviceauth/token",
    "https://auth.openai.com/oauth/token",
  ])(
    "auth-device.bdd-025 ends Codex sign-in when %s denies the region",
    async (endpoint) => {
      const user = newUser();
      mockCodexDeviceAuthProvider();
      server.use(http.post(endpoint, codexRegionDenied));
      const started = await api.requestCodexStart(user, "personal", [200]);
      if (started.status !== 200) {
        throw new Error("Expected a started Codex sign-in");
      }
      const result = await api.requestCodexComplete(
        user,
        started.body.sessionToken,
        [400],
      );
      expect(result.body).toMatchObject({
        error: { code: "CODEX_UNSUPPORTED_REGION" },
      });
    },
  );

  it("auth-device.bdd-026 keeps unrelated Codex provider failures unavailable", async () => {
    server.use(
      http.post(
        "https://auth.openai.com/api/accounts/deviceauth/usercode",
        () => {
          return HttpResponse.json(
            { error: { code: "access_denied", type: "request_forbidden" } },
            { status: 403 },
          );
        },
      ),
    );
    const result = await api.requestCodexStart(newUser(), "personal", [503]);
    expect(result.body).toMatchObject({
      error: { code: "CODEX_DEVICE_AUTH_UNAVAILABLE" },
    });
  });

  it("auth-device.bdd-007 lets only the owner cancel a pending Codex sign-in", async () => {
    const user = newUser({ orgRole: "org:member" });
    const otherMember = newUser({ orgId: user.orgId, orgRole: "org:member" });
    const userCodeRequests: unknown[] = [];
    const polls: unknown[] = [];
    server.use(
      http.post(
        "https://auth.openai.com/api/accounts/deviceauth/usercode",
        async ({ request }) => {
          userCodeRequests.push(await request.json());
          return HttpResponse.json({
            device_auth_id: "device_auth_bdd",
            user_code: "CODEX-BDD",
            interval: "7",
          });
        },
      ),
      http.post(
        "https://auth.openai.com/api/accounts/deviceauth/token",
        async ({ request }) => {
          polls.push(await request.json());
          return HttpResponse.json(
            { error: "authorization_pending" },
            { status: 403 },
          );
        },
      ),
    );

    const started = await api.requestCodexStart(user, "personal", [200]);
    if (started.status !== 200) {
      throw new Error("Expected a started Codex sign-in");
    }
    expect(started.body).toMatchObject({
      type: "codex",
      status: "pending",
      scope: "personal",
      browserUrl: "https://auth.openai.com/codex/device",
      verificationCode: "CODEX-BDD",
      interval: 7,
    });
    expect(started.body.sessionToken).toBeTruthy();
    expect(userCodeRequests).toStrictEqual([
      { client_id: "test-codex-client-id" },
    ]);

    const sessionToken = started.body.sessionToken;
    const first = await api.requestCodexComplete(user, sessionToken, [200]);
    expect(first.body).toStrictEqual({ status: "pending", errorMessage: null });
    expect(polls).toStrictEqual([
      { device_auth_id: "device_auth_bdd", user_code: "CODEX-BDD" },
    ]);

    const foreign = await api.requestCodexCancel(
      otherMember,
      sessionToken,
      [404],
    );
    expect(JSON.stringify(foreign.body)).toContain("NOT_FOUND");

    const cancelled = await api.requestCodexCancel(user, sessionToken, [200]);
    expect(cancelled.body).toStrictEqual({ status: "cancelled" });
    const after = await api.requestCodexComplete(user, sessionToken, [200]);
    expect(after.body).toMatchObject({
      status: "pending",
      errorMessage: "Codex device auth session was cancelled",
    });
  });

  it("auth-device.bdd-012 connects a personal Codex account for an administrator", async () => {
    const user = newUser();
    const openai = mockCodexDeviceAuthProvider();

    const started = await api.requestCodexStart(user, "personal", [200]);
    if (started.status !== 200) {
      throw new Error("Expected a started Codex sign-in");
    }
    expect(started.body).toMatchObject({
      status: "pending",
      browserUrl: "https://auth.openai.com/codex/device",
      verificationCode: "ABCD-EFGH",
      interval: 5,
    });
    expect(openai.userCode).toStrictEqual([
      { client_id: "test-codex-client-id" },
    ]);

    const completed = await api.requestCodexComplete(
      user,
      started.body.sessionToken,
      [200],
    );
    expect(completed.body).toMatchObject({
      status: "complete",
      created: true,
      provider: {
        type: "codex-oauth-token",
        workspaceName: "Personal Acme",
        planType: "plus",
      },
    });
    expect(openai.deviceToken).toHaveLength(1);
    expect(openai.oauthToken).toHaveLength(1);
    const exchange = openai.oauthToken[0];
    expect(exchange?.get("grant_type")).toBe("authorization_code");
    expect(exchange?.get("code")).toBe("auth_code_test");
    expect(exchange?.get("redirect_uri")).toBe(
      "https://auth.openai.com/deviceauth/callback",
    );
    expect(exchange?.get("client_id")).toBe("test-codex-client-id");
    expect(exchange?.get("code_verifier")).toBe("code_verifier_test");

    const listed = await support.listPersonalModelProviders(user, [200]);
    if (listed.status !== 200) {
      throw new Error("Expected the provider list");
    }
    expect(
      listed.body.modelProviders.map((provider) => {
        return provider.type;
      }),
    ).toContain("codex-oauth-token");

    const repeated = await api.requestCodexComplete(
      user,
      started.body.sessionToken,
      [200],
    );
    expect(repeated.body).toStrictEqual({
      status: "pending",
      errorMessage: null,
    });
    expect(openai.deviceToken).toHaveLength(1);

    await support.deletePersonalModelProvider(user, "codex-oauth-token", [204]);
  });

  it("auth-device.bdd-015 refreshes and resets the requested inactive Codex account", async () => {
    mockEnv("CRON_SECRET", "auth-device-cron-secret");
    const cron = setupApp({ context, routes: cronRefreshCodexTokensRoutes })(
      cronRefreshCodexTokensContract,
    );
    const user = newUser({ orgRole: "org:member" });
    await connectCodex(user, {
      accountId: `acct_active_${randomUUID()}`,
      workspaceName: "Active Account",
    });
    const requestedAccountId = `acct_requested_${randomUUID()}`;
    const nowSeconds = Math.floor(now() / 1000);
    const requested = await connectCodex(user, {
      accountId: requestedAccountId,
      workspaceName: "Requested Account",
      accessTokenExpiresAt: nowSeconds - 60,
      refreshedAccessTokenExpiresAt: nowSeconds + 7200,
    });
    expect(requested.provider.isActive).toBeFalsy();
    const consumed: { headers: Headers; body: unknown }[] = [];
    server.use(
      http.post(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
        async ({ request }) => {
          consumed.push({
            headers: request.headers,
            body: await request.json(),
          });
          return HttpResponse.json({ code: "reset", windows_reset: 1 });
        },
      ),
    );
    const refreshesBefore = requested.openai.oauthToken.length;
    await accept(
      cron.refresh({
        headers: { authorization: "Bearer auth-device-cron-secret" },
      }),
      [200],
    );

    const idempotencyKey = randomUUID();
    const reset = await support.resetPersonalModelProviderAccount(
      user,
      requested.provider.id,
      idempotencyKey,
      [200],
    );
    expect(reset.body).toStrictEqual({ outcome: "reset" });
    const expectedRefreshToken = `rt_${requestedAccountId}_synthetic_high_entropy`;
    const refreshIndex = requested.openai.oauthToken.findIndex(
      (body, index) => {
        return (
          index >= refreshesBefore &&
          body.get("grant_type") === "refresh_token" &&
          body.get("refresh_token") === expectedRefreshToken
        );
      },
    );
    expect(refreshIndex).toBeGreaterThanOrEqual(refreshesBefore);
    const refreshed = requested.openai.oauthTokenResponses[refreshIndex];
    expect(consumed).toHaveLength(1);
    expect(consumed[0]?.headers.get("authorization")).toBe(
      `Bearer ${refreshed?.access_token}`,
    );
    expect(consumed[0]?.headers.get("chatgpt-account-id")).toBe(
      requestedAccountId,
    );
    expect(consumed[0]?.body).toStrictEqual({
      redeem_request_id: idempotencyKey,
    });
    await support.deletePersonalModelProvider(user, "codex-oauth-token", [204]);
  });

  it("auth-device.bdd-016 keeps a revoked Codex account from affecting another account", async () => {
    mockEnv("CRON_SECRET", "auth-device-cron-secret");
    const cron = setupApp({ context, routes: cronRefreshCodexTokensRoutes })(
      cronRefreshCodexTokensContract,
    );
    const user = newUser({ orgRole: "org:member" });
    const accountA = `acct_a_${randomUUID()}`;
    const accountB = `acct_b_${randomUUID()}`;
    const a = await connectCodex(user, {
      accountId: accountA,
      workspaceName: "Account A",
      accessTokenExpiresAt: Math.floor(now() / 1000) - 60,
    });
    const b = await connectCodex(user, {
      accountId: accountB,
      workspaceName: "Account B",
      accessTokenExpiresAt: Math.floor(now() / 1000) + 7 * 24 * 3600,
    });
    const expectedRefreshTokenA = `rt_${accountA}_synthetic_high_entropy`;
    const refreshAttempts: string[] = [];
    server.use(
      codexRefreshHandler(
        [expectedRefreshTokenA, `rt_${accountB}_synthetic_high_entropy`],
        (token) => {
          refreshAttempts.push(token);
          if (token !== expectedRefreshTokenA) {
            return HttpResponse.json({}, { status: 503 });
          }
          return HttpResponse.json(
            {
              error: {
                code: "refresh_token_invalidated",
                message: "Your refresh token has been invalidated.",
              },
            },
            { status: 401 },
          );
        },
      ),
    );

    await accept(
      cron.refresh({
        headers: { authorization: "Bearer auth-device-cron-secret" },
      }),
      [200],
    );

    for (let read = 0; read < 2; read += 1) {
      const accounts = await codexAccounts(user, { refresh: true });
      expect(
        accounts.find((provider) => {
          return provider.id === a.provider.id;
        }),
      ).toMatchObject({
        needsReconnect: true,
        lastRefreshErrorCode: "refresh_token_invalidated",
      });
      const listedB = accounts.find((provider) => {
        return provider.id === b.provider.id;
      });
      expect(listedB?.needsReconnect).toBeFalsy();
      expect(listedB?.subscriptionUsage).toBeNull();
    }
    expect(refreshAttempts).toStrictEqual([expectedRefreshTokenA]);
    await support.deletePersonalModelProvider(user, "codex-oauth-token", [204]);
  });

  it("auth-device.bdd-017 keeps one Claude Code account per email and workspace", async () => {
    const user = newUser({ orgRole: "org:member" });
    const connect = async (email: string, workspace: string) => {
      mockClaudeCodeTokenEndpoint({
        accountEmail: email,
        organizationName: workspace,
      });
      const started = await api.requestClaudeCodeStart(
        user,
        "personal",
        [200],
        {
          mode: "add",
        },
      );
      if (started.status !== 200) {
        throw new Error("Expected a started Claude Code sign-in");
      }
      const completed = await api.requestClaudeCodeComplete(
        user,
        started.body.sessionToken,
        `auth_code_test#${stateOf(started.body.browserUrl)}`,
        [200],
      );
      if (
        !("status" in completed.body) ||
        completed.body.status !== "complete"
      ) {
        throw new Error("Expected a completed Claude Code sign-in");
      }
      return completed.body;
    };

    const first = await connect("first@example.com", "First Workspace");
    expect(first.provider.isActive).toBeTruthy();
    const second = await connect("second@example.com", "Second Workspace");
    expect(second.provider.isActive).toBeFalsy();

    await support.activatePersonalModelProviderAccount(
      user,
      second.provider.id,
    );
    const afterActivate = await support.listPersonalModelProviders(user, [200]);
    if (afterActivate.status !== 200) {
      throw new Error("Expected the provider list");
    }
    const claudeAccounts = (list: typeof afterActivate.body) => {
      return list.modelProviders.filter((provider) => {
        return provider.type === "claude-code-oauth-token";
      });
    };
    const activated = claudeAccounts(afterActivate.body);
    expect(activated).toHaveLength(2);
    expect(activated[0]).toMatchObject({
      id: second.provider.id,
      isActive: true,
      accountEmail: "second@example.com",
      workspaceName: "Second Workspace",
    });

    const third = await connect("FIRST@example.com", "First Workspace");
    expect(third.provider.id).toBe(first.provider.id);
    expect(third.created).toBeFalsy();
    const finalList = await support.listPersonalModelProviders(user, [200]);
    if (finalList.status !== 200) {
      throw new Error("Expected the provider list");
    }
    const accounts = claudeAccounts(finalList.body);
    expect(accounts).toHaveLength(2);
    expect(
      accounts.find((provider) => {
        return provider.id === first.provider.id;
      }),
    ).toMatchObject({
      accountEmail: "first@example.com",
      workspaceName: "First Workspace",
      isActive: false,
    });

    await support.deletePersonalModelProvider(
      user,
      "claude-code-oauth-token",
      [204],
    );
  });

  it("auth-device.bdd-021 isolates a new sign-in from other workspaces, providers and older attempts", async () => {
    const user = newUser();
    mockClaudeCodeTokenEndpoint();
    const first = await api.requestClaudeCodeStart(user, "personal", [200]);
    const latest = await api.requestClaudeCodeStart(user, "personal", [200]);
    if (first.status !== 200 || latest.status !== 200) {
      throw new Error("Expected two Claude Code sign-ins");
    }

    const stale = await api.requestClaudeCodeComplete(
      user,
      first.body.sessionToken,
      `auth_code_test#${stateOf(first.body.browserUrl)}`,
      [400],
    );
    expect(JSON.stringify(stale.body)).toContain("session is not ready");

    const { sessionToken, browserUrl } = latest.body;
    const elsewhere = { ...user, orgId: `org_${randomUUID()}` };
    const code = `auth_code_test#${stateOf(browserUrl)}`;
    await api.requestClaudeCodeComplete(elsewhere, sessionToken, code, [404]);
    await api.requestClaudeCodeCancel(elsewhere, sessionToken, [404]);
    await api.requestCodexCancel(user, sessionToken, [404]);
    const connected = await api.requestClaudeCodeComplete(
      user,
      sessionToken,
      code,
      [200],
    );
    expect(connected.body).toMatchObject({ status: "complete", created: true });
  });

  it.each([
    [400, "invalid_grant", 400, "BAD_REQUEST"],
    [400, "invalid_client", 503, "CLAUDE_CODE_DEVICE_AUTH_UNAVAILABLE"],
    [502, "invalid_grant", 503, "CLAUDE_CODE_DEVICE_AUTH_UNAVAILABLE"],
  ] as const)(
    "auth-device.bdd-023 maps Claude token exchange %i %s to HTTP %i",
    async (status, error, expectedStatus, code) => {
      const user = newUser();
      server.use(
        http.post("https://platform.claude.com/v1/oauth/token", () => {
          return HttpResponse.json({ error }, { status });
        }),
      );
      const started = await api.requestClaudeCodeStart(user, "personal", [200]);
      if (started.status !== 200) {
        throw new Error("Expected a started Claude Code sign-in");
      }
      const result = await api.requestClaudeCodeComplete(
        user,
        started.body.sessionToken,
        `auth_code_test#${stateOf(started.body.browserUrl)}`,
        [expectedStatus],
      );
      expect(result.body).toMatchObject({ error: { code } });
    },
  );

  it("auth-device.bdd-022 keeps a late token exchange from linking a cancelled account", async () => {
    const user = newUser();
    const started = await api.requestClaudeCodeStart(user, "personal", [200]);
    if (started.status !== 200) {
      throw new Error("Expected a started Claude Code sign-in");
    }
    const { sessionToken, browserUrl } = started.body;
    const exchanging = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    mockClaudeCodeTokenEndpoint({
      beforeTokenResponse: () => {
        exchanging.resolve();
        return release.promise;
      },
    });
    const completion = api.requestClaudeCodeComplete(
      user,
      sessionToken,
      `auth_code_test#${stateOf(browserUrl)}`,
      [503],
    );
    await Promise.race([
      exchanging.promise,
      completion.then(() => {
        throw new Error("Claude sign-in finished before the token exchange");
      }),
    ]);
    const cancelled = await settleIncludingAbort(
      api.requestClaudeCodeCancel(user, sessionToken, [200]),
    );
    release.resolve();
    const rejected = await completion;
    if (!cancelled.ok) {
      throw cancelled.error;
    }
    expect(rejected.body).toMatchObject({
      error: {
        message: "Device authorization was cancelled or expired",
        code: "CLAUDE_CODE_DEVICE_AUTH_UNAVAILABLE",
      },
    });
    const listed = await support.listPersonalModelProviders(user, [200]);
    expect(listed.body).toMatchObject({ modelProviders: [] });
  });

  it("auth-device.bdd-019 connects Claude Code from a pasted code fragment", async () => {
    const user = newUser();
    const anthropic = mockClaudeCodeTokenEndpoint();

    const started = await api.requestClaudeCodeStart(user, "personal", [200]);
    if (started.status !== 200) {
      throw new Error("Expected a started Claude Code sign-in");
    }
    expect(new URL(started.body.browserUrl).searchParams.get("scope")).toBe(
      "user:profile user:inference",
    );
    const state = stateOf(started.body.browserUrl);

    const completed = await api.requestClaudeCodeComplete(
      user,
      started.body.sessionToken,
      `auth_code_test#${state}`,
      [200],
    );
    expect(completed.body).toMatchObject({
      status: "complete",
      created: true,
      provider: {
        type: "claude-code-oauth-token",
        workspaceName: "Claude User's Organization",
        planType: "pro",
      },
    });
    expect(anthropic.token).toHaveLength(1);
    expect(anthropic.token[0]).toMatchObject({
      grant_type: "authorization_code",
      code: "auth_code_test",
      redirect_uri: "https://platform.claude.com/oauth/code/callback",
      client_id: "test-claude-code-client-id",
      state,
      expires_in: 31_536_000,
      code_verifier: expect.any(String),
    });
    expect(
      anthropic.profile.map((headers) => {
        return {
          anthropicBeta: headers.get("anthropic-beta"),
          cacheControl: headers.get("cache-control"),
          userAgent: headers.get("user-agent"),
        };
      }),
    ).toStrictEqual([
      {
        anthropicBeta: null,
        cacheControl: "no-cache",
        userAgent: "claude-code/2.1.358",
      },
    ]);
    const listed = await support.listPersonalModelProviders(user, [200]);
    if (listed.status !== 200) {
      throw new Error("Expected the provider list");
    }
    expect(
      listed.body.modelProviders.map((provider) => {
        return provider.type;
      }),
    ).toContain("claude-code-oauth-token");

    const repeated = await api.requestClaudeCodeComplete(
      user,
      started.body.sessionToken,
      `auth_code_test#${state}`,
      [400],
    );
    expect(JSON.stringify(repeated.body)).toContain(
      "Claude Code device auth session is not ready",
    );
    await support.deletePersonalModelProvider(
      user,
      "claude-code-oauth-token",
      [204],
    );
  });

  it("auth-device.bdd-020 connects Claude Code after a full callback URL is pasted", async () => {
    const user = newUser({ orgRole: "org:member" });
    mockClaudeCodeTokenEndpoint();

    const started = await api.requestClaudeCodeStart(user, "personal", [200]);
    if (started.status !== 200) {
      throw new Error("Expected a started Claude Code sign-in");
    }
    const callback = new URL("https://platform.claude.com/oauth/code/callback");
    callback.searchParams.set("code", "member_code");
    callback.searchParams.set("state", stateOf(started.body.browserUrl));
    const completed = await api.requestClaudeCodeComplete(
      user,
      started.body.sessionToken,
      callback.toString(),
      [200],
    );
    expect(completed.body).toMatchObject({
      status: "complete",
      provider: {
        type: "claude-code-oauth-token",
        workspaceName: "Claude User's Organization",
        planType: "pro",
      },
    });

    const listed = await support.listPersonalModelProviders(user, [200]);
    if (listed.status !== 200) {
      throw new Error("Expected the provider list");
    }
    const provider = listed.body.modelProviders.find((candidate) => {
      return candidate.type === "claude-code-oauth-token";
    });
    expect(provider).toMatchObject({
      planType: "pro",
      workspaceName: "Claude User's Organization",
      subscriptionUsage: null,
    });
    await support.deletePersonalModelProvider(
      user,
      "claude-code-oauth-token",
      [204],
    );
  });
});
