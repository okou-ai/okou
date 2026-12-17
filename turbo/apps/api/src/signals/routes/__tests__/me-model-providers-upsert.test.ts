import { randomUUID } from "node:crypto";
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
import {
  createCodexExpiryFixture,
  credentials,
  detailsUrl,
  headers,
  jwt,
} from "./helpers/codex-reset-credit-expiry";

const context = testContext();
const mocks = createRouteMocks(context);
const codexFixture = createCodexExpiryFixture(context);
const routes = Object.freeze([
  ...meModelProvidersListRoutes,
  ...meModelProvidersUpsertRoutes,
]);

const CODEX_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage";
const CODEX_CONSUME_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume";
const CODEX_REFRESH_URL = "https://auth.openai.com/oauth/token";
const FIVE_HOURS = 5 * 60 * 60;
const WEEK = 7 * 24 * 60 * 60;

interface CodexProvider {
  usageTokens: (string | null)[];
  usageAccounts: (string | null)[];
  refreshTokens: unknown[];
  consumed: {
    bearer: string | null;
    accountId: string | null;
    body: unknown;
  }[];
}

function codexProvider(options: {
  usage?: (call: number) => Response;
  refresh?: { token: string; rotatedToken?: string; respond: () => Response };
}): CodexProvider {
  const seen: CodexProvider = {
    usageTokens: [],
    usageAccounts: [],
    refreshTokens: [],
    consumed: [],
  };
  const refresh = options.refresh;
  server.use(
    http.get(CODEX_USAGE_URL, ({ request }) => {
      seen.usageTokens.push(request.headers.get("authorization"));
      seen.usageAccounts.push(request.headers.get("chatgpt-account-id"));
      return options.usage
        ? options.usage(seen.usageTokens.length)
        : HttpResponse.json({ plan_type: "pro" });
    }),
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

function usageBody() {
  const fiveHourReset = Math.floor(now() / 1000) + 3600;
  const weeklyReset = Math.floor(now() / 1000) + 3 * 24 * 3600;
  return {
    fiveHourReset,
    weeklyReset,
    body: {
      plan_type: "pro",
      rate_limit: {
        primary_window: {
          used_percent: 25,
          limit_window_seconds: FIVE_HOURS,
          reset_at: fiveHourReset,
        },
        secondary_window: {
          used_percent: 40,
          limit_window_seconds: WEEK,
          reset_at: weeklyReset,
        },
      },
    },
  };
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
    http.get("https://api.anthropic.com/api/oauth/usage", () => {
      return HttpResponse.json({});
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
    http.get("https://api.anthropic.com/api/oauth/usage", () => {
      return HttpResponse.json({});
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

test("me-model-providers-upsert-009 imports Codex auth.json with ID-token account, plan, credits and usage", async () => {
  const usage = usageBody();
  const seen = codexProvider({
    usage: () => {
      return HttpResponse.json({
        ...usage.body,
        workspace: { name: "Personal Acme" },
        rate_limit_reset_credits: { available_count: 3 },
      });
    },
  });
  const earliest = new Date(now() + 2 * 3_600_000).toISOString();
  server.use(
    http.get(detailsUrl, () => {
      return HttpResponse.json({
        credits: [
          {
            status: "redeemed",
            expires_at: new Date(now() + 600_000).toISOString(),
          },
          {
            status: "available",
            expires_at: new Date(now() + 9 * 3_600_000).toISOString(),
          },
          { status: "available", expires_at: earliest },
          { status: "available", expires_at: null },
        ],
      });
    }),
  );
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
        },
      }),
    },
  });

  const imported = await importCodex(raw);
  const providers = await imported.list();

  expect(seen.usageAccounts[0]).toBe(idTokenAccountId);
  expect(imported.created.body.provider).toMatchObject({
    type: "codex-oauth-token",
    workspaceName: "Personal Acme",
    planType: "pro",
    subscriptionResetPeriod: "weekly",
    subscriptionNextResetAt: new Date(usage.weeklyReset * 1000).toISOString(),
    needsReconnect: false,
  });
  expect(providers).toHaveLength(1);
  expect(providers[0]).toMatchObject({
    id: imported.created.body.provider.id,
    accountEmail: "codex-owner@example.com",
    subscriptionResetCredits: 3,
    subscriptionResetCreditsNextExpiresAt: earliest,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 25,
        resetAt: new Date(usage.fiveHourReset * 1000).toISOString(),
        windowSeconds: FIVE_HOURS,
      },
      weekly: {
        usedPercent: 40,
        resetAt: new Date(usage.weeklyReset * 1000).toISOString(),
        windowSeconds: WEEK,
      },
    },
  });
});

test("me-model-providers-upsert-011 consumes a Codex reset credit with the idempotency key", async () => {
  const seen = codexProvider({
    usage: () => {
      return HttpResponse.json({
        plan_type: "pro",
        rate_limit_reset_credits: { available_count: 2 },
      });
    },
  });
  const fixture = await codexFixture();
  const idempotencyKey = randomUUID();

  fixture.session();
  const result = await accept(resetByType(idempotencyKey), [200]);

  expect(result.body).toMatchObject({ outcome: "reset" });
  expect(seen.consumed).toStrictEqual([
    {
      bearer: `Bearer ${fixture.auth.accessToken}`,
      accountId: fixture.auth.accountId,
      body: { redeem_request_id: idempotencyKey },
    },
  ]);
});

test("me-model-providers-upsert-012 consumes a reset credit using the stored Codex token without on-demand refresh", async () => {
  const seen = codexProvider({});
  const auth = expiredCredentials();
  const fixture = await codexFixture({ auth });
  const idempotencyKey = randomUUID();

  fixture.session();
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
  const fixture = await codexFixture({ auth });

  await accept(
    cron.refresh({
      headers: { authorization: "Bearer upsert-cron-secret" },
    }),
    [200],
  );

  fixture.session();
  const reset = await setupApp({
    context,
    routes: meModelProviderAccountRoutes,
  })(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
    headers,
    params: { id: fixture.id },
    body: { idempotencyKey: randomUUID() },
  });
  const providers = await fixture.list();

  expect(reset.status).toBe(500);
  expect(seen.refreshTokens).toStrictEqual([storedRefreshToken(auth)]);
  expect(seen.consumed).toHaveLength(0);
  expect(providers).toHaveLength(1);
  expect(providers[0]).toMatchObject({
    id: fixture.id,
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
  const usage = usageBody();
  const auth = expiredCredentials();
  const seen = codexProvider({
    refresh: {
      token: storedRefreshToken(auth),
      rotatedToken: fresh.rotatedToken,
      respond: fresh.response,
    },
    usage: () => {
      return HttpResponse.json(usage.body);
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
      subscriptionUsage: {
        fiveHour: { usedPercent: 25 },
        weekly: { usedPercent: 40 },
      },
    });
  }
  expect(seen.refreshTokens).toStrictEqual([storedRefreshToken(auth)]);
  expect(seen.usageTokens).toStrictEqual([
    `Bearer ${auth.accessToken}`,
    `Bearer ${fresh.accessToken}`,
    `Bearer ${fresh.accessToken}`,
  ]);
  expect(seen.usageAccounts).toStrictEqual([
    auth.accountId,
    auth.accountId,
    auth.accountId,
  ]);
});

test("me-model-providers-upsert-019 keeps the Codex provider through an upstream usage outage", async () => {
  const usage = usageBody();
  const seen = codexProvider({
    usage: (call) => {
      return call <= 2
        ? HttpResponse.json({ detail: "unavailable" }, { status: 503 })
        : HttpResponse.json(usage.body);
    },
  });

  const imported = await importCodex(credentials().raw);
  const during = await imported.list();
  const recovered = await imported.list();

  const id = imported.created.body.provider.id;
  expect(during).toHaveLength(1);
  expect(during[0]).toMatchObject({
    id,
    needsReconnect: false,
    lastRefreshErrorCode: null,
  });
  expect(during[0]?.subscriptionUsage ?? null).toBeNull();
  expect(seen.refreshTokens).toHaveLength(0);
  expect(recovered).toHaveLength(1);
  expect(recovered[0]).toMatchObject({
    id,
    subscriptionUsage: {
      fiveHour: { usedPercent: 25 },
      weekly: { usedPercent: 40 },
    },
  });
  expect(seen.usageTokens).toHaveLength(3);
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

test("imports Codex using the live five-hour reset when the weekly window omits reset_at", async () => {
  const start = Date.UTC(2030, 0, 1, 12, 0, 0);
  mockNow(start);
  const fiveHourReset = start / 1000 + 3600;
  codexProvider({
    usage: (call) => {
      if (call === 1) {
        return HttpResponse.json({
          plan_type: "pro",
          rate_limit: {
            primary_window: {
              used_percent: 40,
              limit_window_seconds: FIVE_HOURS,
              reset_at: fiveHourReset,
            },
            secondary_window: {
              used_percent: 20,
              limit_window_seconds: WEEK,
            },
          },
        });
      }
      return HttpResponse.json({ error: "unavailable" }, { status: 503 });
    },
  });

  const imported = await importCodex(credentials().raw);
  const expected = {
    subscriptionResetPeriod: "5-hour window",
    subscriptionNextResetAt: new Date(fiveHourReset * 1000).toISOString(),
  };
  expect(imported.created.body.provider).toMatchObject(expected);
  expect((await imported.list())[0]).toMatchObject(expected);
});

test("does not persist a Codex reset period on import when no window has reset_at", async () => {
  const start = Date.UTC(2030, 0, 1, 12, 0, 0);
  mockNow(start);
  codexProvider({
    usage: () => {
      return HttpResponse.json({
        plan_type: "pro",
        rate_limit: {
          primary_window: {
            used_percent: 40,
            limit_window_seconds: FIVE_HOURS,
          },
        },
      });
    },
  });

  const imported = await importCodex(credentials().raw);
  expect(imported.created.body.provider).toMatchObject({
    subscriptionResetPeriod: null,
    subscriptionNextResetAt: null,
  });
});

const ANTIGRAVITY_TOKEN_URL = "https://oauth2.googleapis.com/token";
const ANTIGRAVITY_USERINFO_URL =
  "https://www.googleapis.com/oauth2/v1/userinfo";
const ANTIGRAVITY_LOAD_CODE_ASSIST_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:loadCodeAssist$/;
const ANTIGRAVITY_QUOTA_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:retrieveUserQuotaSummary$/;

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
        readonly planName?: string;
      }
    >
  >;
}) {
  const exchanges: URLSearchParams[] = [];
  const tokenByAccess = new Map<
    string,
    { readonly id: string; readonly email: string; readonly planName?: string }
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
    http.post(ANTIGRAVITY_LOAD_CODE_ASSIST_URL, ({ request }) => {
      const token = (request.headers.get("authorization") ?? "").replace(
        /^Bearer /,
        "",
      );
      const account = tokenByAccess.get(token);
      return HttpResponse.json({
        cloudaicompanionProject: "default-cloud-project",
        currentTier: {
          id: "pro-tier",
          name: account?.planName ?? "Google AI Pro",
        },
      });
    }),
    http.post(ANTIGRAVITY_QUOTA_URL, () => {
      return HttpResponse.json({
        groups: [
          {
            displayName: "Gemini",
            buckets: [
              {
                bucketId: "gemini-5h",
                window: "5h",
                remainingFraction: 0.8,
                resetTime: new Date(now() + 3_600_000).toISOString(),
              },
            ],
          },
        ],
      });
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
        planName: "Google AI Pro",
      },
      "agy-refresh-1-rotated": {
        id: "google-sub-1",
        email: "first@example.test",
        scope:
          "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/aicode",
        planName: "Google AI Ultra",
      },
      "agy-refresh-2": {
        id: "google-sub-2",
        email: "second@example.test",
        scope:
          "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/aicode",
        planName: "Google AI Pro",
      },
    },
  });

  // Regular member without _geminiAntigravity enabled should still succeed.
  const client = member();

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
    planType: "Google AI Pro",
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
  expect(updated.body.provider.planType).toBe("Google AI Ultra");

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
