import { randomUUID } from "node:crypto";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { cronRefreshCodexTokensContract } from "@okouai/api-contracts/contracts/cron";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersByTypeContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { cronRefreshCodexTokensRoutes } from "../cron-refresh-codex-tokens";
import { codexRefreshHandler } from "./helpers/codex-refresh";
import { meModelProvidersListRoutes } from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { meModelProvidersResetSubscriptionRoutes } from "../me-model-providers-reset-subscription";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { createRouteMocks } from "./helpers/route-test";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { credentials, headers, jwt } from "./helpers/codex-reset-credit-expiry";

const context = testContext();
const mocks = createRouteMocks(context);
const routes = Object.freeze([
  ...meModelProvidersListRoutes,
  ...meModelProvidersUpsertRoutes,
]);

const CODEX_CONSUME_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume";
const CODEX_REFRESH_URL = "https://auth.openai.com/oauth/token";

interface CodexProvider {
  refreshTokens: unknown[];
  consumed: {
    bearer: string | null;
    accountId: string | null;
    body: unknown;
  }[];
}

function codexProvider(options: {
  refresh?: { token: string; rotatedToken?: string; respond: () => Response };
}): CodexProvider {
  const seen: CodexProvider = {
    refreshTokens: [],
    consumed: [],
  };
  const refresh = options.refresh;
  server.use(
    refresh
      ? codexRefreshHandler(
          refresh.rotatedToken
            ? [refresh.token, refresh.rotatedToken]
            : [refresh.token],
          (token) => {
            seen.refreshTokens.push(token);
            return token === refresh.token
              ? refresh.respond()
              : HttpResponse.json({ error: "unexpected" }, { status: 503 });
          },
        )
      : http.post(CODEX_REFRESH_URL, async ({ request }) => {
          const body = (await request.json()) as { refresh_token?: unknown };
          seen.refreshTokens.push(body.refresh_token);
          return HttpResponse.json({ error: "unexpected" }, { status: 500 });
        }),
    http.post(CODEX_CONSUME_URL, async ({ request }) => {
      seen.consumed.push({
        bearer: request.headers.get("authorization"),
        accountId: request.headers.get("chatgpt-account-id"),
        body: await request.json(),
      });
      return HttpResponse.json({ code: "reset", windows_reset: 1 });
    }),
  );
  return seen;
}

function expiredCredentials() {
  return credentials(
    randomUUID(),
    jwt({ exp: Math.floor(now() / 1000) - 3600, jti: randomUUID() }),
  );
}

function freshTokens() {
  const accessToken = jwt({
    exp: Math.floor(now() / 1000) + 3600,
    jti: randomUUID(),
  });
  const rotatedToken = `rotated-${randomUUID()}`;
  return {
    accessToken,
    rotatedToken,
    response: () => {
      return HttpResponse.json({
        access_token: accessToken,
        refresh_token: rotatedToken,
        expires_in: 3600,
      });
    },
  };
}

function storedRefreshToken(auth: ReturnType<typeof credentials>) {
  const parsed = JSON.parse(auth.raw) as { tokens: { refresh_token: string } };
  return parsed.tokens.refresh_token;
}

async function importCodex(raw: string) {
  const client = member();
  const created = await client.upsert({
    headers,
    body: {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: { CODEX_AUTH_JSON: raw },
    },
  });
  const list = async (refresh = false) => {
    const result = await accept(
      client.list({
        headers,
        ...(refresh ? { query: { refresh: "true" } } : {}),
      }),
      [200],
    );
    return result.body.modelProviders;
  };
  return { created: await accept(Promise.resolve(created), [201]), list };
}

async function resetByType(idempotencyKey: string) {
  return await setupApp({
    context,
    routes: meModelProvidersResetSubscriptionRoutes,
  })(personalModelProvidersByTypeContract).resetSubscriptionUsage({
    headers,
    params: { type: "codex-oauth-token" },
    body: { idempotencyKey },
  });
}

function member() {
  const userId = `user_upsert_${randomUUID()}`;
  const orgId = `org_upsert_${randomUUID()}`;
  mocks.clerk.session(userId, orgId);
  return setupApp({ context, routes })(personalModelProvidersMainContract);
}

function claudeProfile(profile: Record<string, unknown>) {
  server.use(
    http.get("https://api.anthropic.com/api/oauth/profile", () => {
      return HttpResponse.json(profile);
    }),
  );
}

function codexAuthJson(tokens: Record<string, unknown>) {
  return JSON.stringify({ tokens });
}

test("me-model-providers-upsert-003 creates a personal Claude Code OAuth provider", async () => {
  claudeProfile({});
  const client = member();

  const result = await accept(
    client.upsert({
      headers,
      body: {
        type: "claude-code-oauth-token",
        secret: `sk-ant-oat01-${randomUUID()}`,
      },
    }),
    [201],
  );

  expect(result.body).toMatchObject({
    created: true,
    provider: { type: "claude-code-oauth-token", framework: "claude-code" },
  });
});

test("me-model-providers-upsert-004 shows a Claude Max 5x account as plan max", async () => {
  claudeProfile({
    account: { uuid: randomUUID(), email: "max@example.com" },
    organization: {
      uuid: randomUUID(),
      name: "Max Workspace",
      organization_type: "claude_max",
      rate_limit_tier: "default_claude_max_5x",
    },
  });
  const client = member();

  const created = await accept(
    client.upsert({
      headers,
      body: {
        type: "claude-code-oauth-token",
        secret: `sk-ant-oat01-${randomUUID()}`,
      },
    }),
    [201],
  );
  const listed = await accept(client.list({ headers }), [200]);

  expect(created.body.provider.planType).toBe("max");
  expect(listed.body.modelProviders).toHaveLength(1);
  expect(listed.body.modelProviders[0]?.planType).toBe("max");
});

test("me-model-providers-upsert-006 reuses a legacy Claude account after recovering its uuid identity", async () => {
  const legacySecret = `sk-ant-oat01-${randomUUID()}`;
  const replacementSecret = `sk-ant-oat01-${randomUUID()}`;
  const accountUuid = randomUUID();
  const organizationUuid = randomUUID();
  let profileAvailable = false;
  server.use(
    http.get("https://api.anthropic.com/api/oauth/profile", ({ request }) => {
      if (!profileAvailable) {
        return HttpResponse.json({ error: "unavailable" }, { status: 503 });
      }
      const legacy =
        request.headers.get("authorization") === `Bearer ${legacySecret}`;
      return HttpResponse.json({
        account: {
          uuid: accountUuid,
          email: legacy ? "old-name@example.com" : "claude@example.com",
          has_claude_pro: true,
        },
        organization: {
          uuid: organizationUuid,
          name: legacy ? "Old Workspace" : "Recovered Workspace",
          organization_type: "claude_pro",
        },
      });
    }),
  );
  const client = member();
  mockNow(Date.parse("2026-03-01T00:00:00.000Z"));
  const legacy = await accept(
    client.upsert({
      headers,
      body: { type: "claude-code-oauth-token", secret: legacySecret },
    }),
    [201],
  );
  expect(legacy.body.provider).toMatchObject({
    hideAccountIdentity: false,
    accountEmail: null,
    workspaceName: null,
  });

  profileAvailable = true;
  mockNow(Date.parse("2026-03-02T00:00:00.000Z"));
  const replaced = await accept(
    client.upsert({
      headers,
      body: { type: "claude-code-oauth-token", secret: replacementSecret },
    }),
    [200],
  );
  const listed = await accept(client.list({ headers }), [200]);

  expect(replaced.body.created).toBeFalsy();
  expect(replaced.body.provider).toMatchObject({
    id: legacy.body.provider.id,
    modelProviderId: legacy.body.provider.modelProviderId,
    createdAt: legacy.body.provider.createdAt,
    updatedAt: "2026-03-02T00:00:00.000Z",
    accountEmail: "claude@example.com",
    workspaceName: "Recovered Workspace",
    planType: "pro",
    isActive: true,
  });
  expect(
    listed.body.modelProviders.map(({ id, accountEmail }) => {
      return { id, accountEmail };
    }),
  ).toStrictEqual([
    { id: legacy.body.provider.id, accountEmail: "claude@example.com" },
  ]);
});

test("me-model-providers-upsert-009 imports account, plan and workspace from the Codex ID token before the first Run", async () => {
  const seen = codexProvider({});
  const idTokenAccountId = randomUUID();
  const raw = JSON.stringify({
    tokens: {
      access_token: jwt({ exp: Math.floor(now() / 1000) + 7200 }),
      refresh_token: `refresh-${randomUUID()}`,
      account_id: randomUUID(),
      id_token: jwt({
        email: "codex-owner@example.com",
        "https://api.openai.com/auth": {
          chatgpt_account_id: idTokenAccountId,
          chatgpt_plan_type: "pro",
          chatgpt_workspace_name: "Personal Acme",
        },
      }),
    },
  });

  const imported = await importCodex(raw);
  const providers = await imported.list();

  expect(imported.created.body.provider).toMatchObject({
    type: "codex-oauth-token",
    workspaceName: "Personal Acme",
    planType: "pro",
    subscriptionResetPeriod: null,
    subscriptionNextResetAt: null,
    needsReconnect: false,
  });
  expect(providers).toHaveLength(1);
  expect(providers[0]).toMatchObject({
    id: imported.created.body.provider.id,
    accountEmail: "codex-owner@example.com",
    subscriptionResetCreditsNextExpiresAt: null,
    subscriptionUsage: null,
    subscriptionUsageCachedAt: null,
  });
  expect(providers[0]?.subscriptionResetCredits).toBeUndefined();
  await accept(resetByType(randomUUID()), [200]);
  expect(seen.consumed[0]?.accountId).toBe(idTokenAccountId);
});

test("me-model-providers-upsert-011 consumes a Codex reset credit with the idempotency key", async () => {
  const seen = codexProvider({});
  const auth = credentials();
  await importCodex(auth.raw);
  const idempotencyKey = randomUUID();

  const result = await accept(resetByType(idempotencyKey), [200]);

  expect(result.body).toMatchObject({ outcome: "reset" });
  expect(seen.consumed).toStrictEqual([
    {
      bearer: `Bearer ${auth.accessToken}`,
      accountId: auth.accountId,
      body: { redeem_request_id: idempotencyKey },
    },
  ]);
});

test("me-model-providers-upsert-012 consumes a reset credit using the stored Codex token without on-demand refresh", async () => {
  const seen = codexProvider({});
  const auth = expiredCredentials();
  await importCodex(auth.raw);
  const idempotencyKey = randomUUID();

  const result = await accept(resetByType(idempotencyKey), [200]);

  expect(result.body).toMatchObject({ outcome: "reset" });
  expect(seen.refreshTokens).toHaveLength(0);
  expect(seen.consumed).toStrictEqual([
    {
      bearer: `Bearer ${auth.accessToken}`,
      accountId: auth.accountId,
      body: { redeem_request_id: idempotencyKey },
    },
  ]);
});

test("me-model-providers-upsert-013 rejects reset-credit consumption after scheduled refresh marks the account for reconnect", async () => {
  mockEnv("CRON_SECRET", "upsert-cron-secret");
  const cron = setupApp({ context, routes: cronRefreshCodexTokensRoutes })(
    cronRefreshCodexTokensContract,
  );
  const auth = expiredCredentials();
  const seen = codexProvider({
    refresh: {
      token: storedRefreshToken(auth),
      respond: () => {
        return HttpResponse.json(
          {
            error: {
              code: "refresh_token_expired",
              message: "refresh token expired",
            },
          },
          { status: 401 },
        );
      },
    },
  });
  const fixture = await importCodex(auth.raw);

  await accept(
    cron.refresh({
      headers: { authorization: "Bearer upsert-cron-secret" },
    }),
    [200],
  );

  const reset = await setupApp({
    context,
    routes: meModelProviderAccountRoutes,
  })(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
    headers,
    params: { id: fixture.created.body.provider.id },
    body: { idempotencyKey: randomUUID() },
  });
  const providers = await fixture.list();

  expect(reset.status).toBe(500);
  expect(seen.refreshTokens).toStrictEqual([storedRefreshToken(auth)]);
  expect(seen.consumed).toHaveLength(0);
  expect(providers).toHaveLength(1);
  expect(providers[0]).toMatchObject({
    id: fixture.created.body.provider.id,
    needsReconnect: true,
    lastRefreshErrorCode: "refresh_token_expired",
  });
});

test("me-model-providers-upsert-015 uses the stored rotated token after scheduled refresh without triggering refresh during list", async () => {
  mockEnv("CRON_SECRET", "upsert-cron-secret");
  const cron = setupApp({ context, routes: cronRefreshCodexTokensRoutes })(
    cronRefreshCodexTokensContract,
  );
  const fresh = freshTokens();
  const auth = expiredCredentials();
  const seen = codexProvider({
    refresh: {
      token: storedRefreshToken(auth),
      rotatedToken: fresh.rotatedToken,
      respond: fresh.response,
    },
  });

  const imported = await importCodex(auth.raw);
  await accept(
    cron.refresh({
      headers: { authorization: "Bearer upsert-cron-secret" },
    }),
    [200],
  );
  const first = await imported.list(true);
  const second = await imported.list(true);

  const id = imported.created.body.provider.id;
  expect(imported.created.body.provider.needsReconnect).toBeFalsy();
  for (const providers of [first, second]) {
    expect(providers).toHaveLength(1);
    expect(providers[0]).toMatchObject({
      id,
      needsReconnect: false,
      subscriptionUsage: null,
    });
  }
  expect(seen.refreshTokens).toStrictEqual([storedRefreshToken(auth)]);
  await accept(resetByType(randomUUID()), [200]);
  expect(seen.consumed[0]).toMatchObject({
    bearer: `Bearer ${fresh.accessToken}`,
    accountId: auth.accountId,
  });
});

test("me-model-providers-upsert-020 rejects Codex auth.json without a refresh token", async () => {
  const client = member();
  const accountId = randomUUID();

  const result = await accept(
    client.upsert({
      headers,
      body: {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: codexAuthJson({
            access_token: jwt({ exp: Math.floor(now() / 1000) + 3600 }),
            account_id: accountId,
            id_token: jwt({
              "https://api.openai.com/auth": {
                chatgpt_account_id: accountId,
                chatgpt_plan_type: "plus",
              },
            }),
          }),
        },
      },
    }),
    [400],
  );

  expect(result.body.error.code).toBe("CODEX_AUTH_JSON_SHAPE_INVALID");
});

test("me-model-providers-upsert-021 rejects a free-plan Codex account", async () => {
  const client = member();
  const accountId = randomUUID();

  const result = await accept(
    client.upsert({
      headers,
      body: {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: codexAuthJson({
            access_token: jwt({ exp: Math.floor(now() / 1000) + 3600 }),
            refresh_token: `refresh-${randomUUID()}`,
            account_id: accountId,
            id_token: jwt({
              "https://api.openai.com/auth": {
                chatgpt_account_id: accountId,
                chatgpt_plan_type: "free",
              },
            }),
          }),
        },
      },
    }),
    [400],
  );

  expect(result.body.error.code).toBe("CODEX_FREE_PLAN_REJECTED");
});

const ANTIGRAVITY_TOKEN_URL = "https://oauth2.googleapis.com/token";
const ANTIGRAVITY_USERINFO_URL =
  "https://www.googleapis.com/oauth2/v1/userinfo";

function configureAntigravityOAuth() {
  const clientId = `client-${randomUUID()}.apps.googleusercontent.com`;
  const clientSecret = `secret-${randomUUID()}`;
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", clientId);
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", clientSecret);
  return { clientId, clientSecret };
}

function mockAntigravityGoogle(options: {
  readonly accounts: Readonly<
    Record<
      string,
      {
        readonly id: string;
        readonly email: string;
        readonly accessToken?: string;
        readonly scope?: string;
      }
    >
  >;
}) {
  const exchanges: URLSearchParams[] = [];
  const tokenByAccess = new Map<
    string,
    { readonly id: string; readonly email: string }
  >();
  server.use(
    http.post(ANTIGRAVITY_TOKEN_URL, async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      exchanges.push(form);
      const refreshToken = form.get("refresh_token") ?? "";
      const account = options.accounts[refreshToken];
      if (!account) {
        return HttpResponse.json(
          {
            error: "invalid_grant",
            error_description: "Token has been revoked",
          },
          { status: 400 },
        );
      }
      const accessToken = account.accessToken ?? `access-${account.id}`;
      tokenByAccess.set(accessToken, account);
      return HttpResponse.json({
        access_token: accessToken,
        expires_in: 3600,
        ...(account.scope === undefined ? {} : { scope: account.scope }),
      });
    }),
    http.get(ANTIGRAVITY_USERINFO_URL, ({ request }) => {
      const token = (request.headers.get("authorization") ?? "").replace(
        /^Bearer /,
        "",
      );
      const account = tokenByAccess.get(token);
      if (!account) {
        return HttpResponse.json({ error: "unauthorized" }, { status: 401 });
      }
      return HttpResponse.json({ id: account.id, email: account.email });
    }),
  );
  return { exchanges };
}

test("imports, updates, and adds personal Antigravity subscriptions from local refresh tokens without requiring the feature switch", async () => {
  const oauth = configureAntigravityOAuth();
  const google = mockAntigravityGoogle({
    accounts: {
      "agy-refresh-1": {
        id: "google-sub-1",
        email: "first@example.test",
        scope:
          "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/aicode",
      },
      "agy-refresh-1-rotated": {
        id: "google-sub-1",
        email: "first@example.test",
        scope:
          "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/aicode",
      },
      "agy-refresh-2": {
        id: "google-sub-2",
        email: "second@example.test",
        scope:
          "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/aicode",
      },
    },
  });

  const actor = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GeminiAntigravity]: false,
  });
  mocks.clerk.session(actor.userId, actor.orgId);
  const client = setupApp({ context, routes })(
    personalModelProvidersMainContract,
  );

  const first = await accept(
    client.upsert({
      headers,
      body: { type: "antigravity", secret: "agy-refresh-1" },
    }),
    [201],
  );
  expect(first.body.created).toBeTruthy();
  expect(first.body.provider).toMatchObject({
    type: "antigravity",
    accountEmail: "first@example.test",
    planType: null,
    needsReconnect: false,
  });
  expect(google.exchanges[0]?.get("client_id")).toBe(oauth.clientId);
  expect(google.exchanges[0]?.get("client_secret")).toBe(oauth.clientSecret);
  expect(google.exchanges[0]?.get("grant_type")).toBe("refresh_token");
  expect(google.exchanges[0]?.get("refresh_token")).toBe("agy-refresh-1");

  // Re-syncing the same Google identity updates the existing account in place.
  const updated = await accept(
    client.upsert({
      headers,
      body: { type: "antigravity", secret: "agy-refresh-1-rotated" },
    }),
    [200],
  );
  expect(updated.body.created).toBeFalsy();
  expect(updated.body.provider.id).toBe(first.body.provider.id);
  expect(updated.body.provider.planType).toBeNull();

  // Syncing a distinct Google identity adds a second account without replacing the first.
  const second = await accept(
    client.upsert({
      headers,
      body: { type: "antigravity", secret: "agy-refresh-2" },
    }),
    [201],
  );
  expect(second.body.created).toBeTruthy();
  expect(second.body.provider.id).not.toBe(first.body.provider.id);
  expect(second.body.provider.accountEmail).toBe("second@example.test");

  const listed = await accept(client.list({ headers }), [200]);
  const antigravityAccounts = listed.body.modelProviders.filter((p) => {
    return p.type === "antigravity";
  });
  expect(antigravityAccounts).toHaveLength(2);
  expect(
    antigravityAccounts
      .map((p) => {
        return p.accountEmail;
      })
      .sort(),
  ).toStrictEqual(["first@example.test", "second@example.test"]);
});

test("rejects invalid, missing-scope, and unconfigured Antigravity refresh token imports", async () => {
  const client = member();

  const missingSecret = await accept(
    client.upsert({
      headers,
      body: { type: "antigravity" },
    }),
    [400],
  );
  expect(missingSecret.body.error.message).toContain("secret");

  // Unconfigured OAuth client returns 503.
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", undefined);
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", undefined);
  const unconfigured = await accept(
    client.upsert({
      headers,
      body: { type: "antigravity", secret: "any-token" },
    }),
    [503],
  );
  expect(unconfigured.body.error.code).toBe("NOT_CONFIGURED");

  configureAntigravityOAuth();
  mockAntigravityGoogle({
    accounts: {
      "missing-aicode-scope": {
        id: "google-sub-3",
        email: "noscope@example.test",
        scope: "https://www.googleapis.com/auth/cloud-platform",
      },
    },
  });

  const revoked = await accept(
    client.upsert({
      headers,
      body: { type: "antigravity", secret: "revoked-refresh-token" },
    }),
    [400],
  );
  expect(revoked.body.error.message).toContain("invalid or expired");

  const missingScope = await accept(
    client.upsert({
      headers,
      body: { type: "antigravity", secret: "missing-aicode-scope" },
    }),
    [400],
  );
  expect(missingScope.body.error.message).toContain("Antigravity access");
});
