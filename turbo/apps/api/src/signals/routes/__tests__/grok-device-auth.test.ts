import { randomUUID } from "node:crypto";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { grokDeviceAuthContract } from "@okouai/api-contracts/contracts/grok-device-auth";
import { modelCatalogContract } from "@okouai/api-contracts/contracts/model-catalog";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import {
  DISABLED_PAID_TOOLS_ENV_VAR,
  ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR,
  ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR,
} from "@okouai/api-contracts/contracts/paid-tools";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/contracts/claude-code-device-auth";
import { codexDeviceAuthContract } from "@okouai/api-contracts/contracts/codex-device-auth";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { webhookSubscriptionUsageContract } from "@okouai/api-contracts/contracts/webhooks";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { readBuildTemplateCliVersions } from "../../../../scripts/subscription-usage-cli-capture.mjs";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import androidClientCompatibility from "../../../lib/android-client-compatibility.json";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { createDeferredPromise } from "../../utils";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  grokDeviceAuthRoutes,
  antigravityDeviceAuthRoutes,
  claudeCodeDeviceAuthRoutes,
  codexDeviceAuthRoutes,
} from "../model-provider-device-auth";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { modelCatalogRoutes } from "../model-catalog";
import { modelsV2Routes } from "../models";
import { runModelsRoutes } from "../run-models";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { webhooksSubscriptionUsageRoutes } from "../webhooks-subscription-usage";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { captureAblyPublications } from "./helpers/ably-publications";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { setPaidToolDisabled } from "./helpers/paid-tools";
import { publicRunOwner } from "./helpers/public-run-owner";
import { mockSecretKmsHttp } from "./helpers/secret-kms-http";
import { createMcpWebApi } from "./helpers/mcp-web-api";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const add = { headers, body: { scope: "personal", mode: "add" } } as const;
const issuer = "https://auth.x.ai/oauth2";
const settingsUrl = "https://cli-chat-proxy.grok.com/v1/settings";
const code = Object.freeze({
  user_code: "TEST-CODE",
  device_code: "private-device-code",
  verification_uri: "https://accounts.x.ai/device",
  expires_in: 90,
  interval: 2,
});
const tokens = Object.freeze({
  access_token: "test-access",
  refresh_token: "test-refresh",
  expires_in: 3600,
});

function setup() {
  const member = {
    orgId: `org_${randomUUID()}`,
    userId: `user_${randomUUID()}`,
  };
  createRouteMocks(context).clerk.session(member.userId, member.orgId);
  const api = setupApp({ context, routes: grokDeviceAuthRoutes })(
    grokDeviceAuthContract,
  );
  const subscriptions = setupApp({
    context,
    routes: meModelProvidersListRoutes,
  })(personalModelProvidersMainContract);
  const accounts = setupApp({ context, routes: meModelProviderAccountRoutes })(
    personalModelProviderAccountsByIdContract,
  );
  const requests: URLSearchParams[] = [];
  const polls: URLSearchParams[] = [];
  const lookups: (string | null)[] = [];
  const upstream = { subject: "first", errors: [] as string[] };
  server.use(
    http.get(settingsUrl, () => {
      return HttpResponse.json({ allow_access: true });
    }),
    http.post(issuer + "/device/code", async ({ request }) => {
      requests.push(new URLSearchParams(await request.text()));
      return HttpResponse.json(code);
    }),
    http.post(issuer + "/token", async ({ request }) => {
      polls.push(new URLSearchParams(await request.text()));
      const error = upstream.errors.shift();
      return error
        ? HttpResponse.json(
            { error, error_description: "provider details" },
            { status: 400 },
          )
        : HttpResponse.json(tokens);
    }),
    http.get(issuer + "/userinfo", ({ request }) => {
      lookups.push(request.headers.get("authorization"));
      return HttpResponse.json({
        sub: upstream.subject,
        email: upstream.subject + "@example.com",
        email_verified: true,
      });
    }),
  );
  mockOptionalEnv("GROK_OAUTH_CLIENT_ID", "test-client");
  mockNow(now());
  return {
    api,
    accounts,
    member,
    upstream,
    polls,
    requests,
    lookups,
    toggle(enabled: boolean) {
      return updateFeatureSwitchesForUser(context, member, {
        [FeatureSwitchKey.GrokSubscription]: enabled,
      });
    },
    async list(authorization: string = headers.authorization) {
      const result = await accept(
        subscriptions.list({ headers: { authorization } }),
        [200],
      );
      return result.body.modelProviders;
    },
    async start(accountId?: string) {
      const result = await accept(
        api.start(
          accountId
            ? {
                headers,
                body: {
                  scope: "personal",
                  mode: "reconnect",
                  modelProviderId: accountId,
                },
              }
            : add,
        ),
        [200],
      );
      return result.body;
    },
    async connect(subject: string, accountId?: string) {
      upstream.subject = subject;
      const started = await this.start(accountId);
      mockNow(now() + started.interval * 1000);
      const result = await accept(
        api.complete({ headers, body: { sessionToken: started.sessionToken } }),
        [200],
      );
      expect(result.body).toStrictEqual({ status: "complete" });
    },
  };
}

test("grok-device-auth-001 requires opt-in for add and keeps secrets out of the web responses", async () => {
  const fixture = setup();
  const { api, polls, requests, lookups, toggle } = fixture;
  await accept(api.start(add), [404]);
  await toggle(true);
  mockOptionalEnv("GROK_OAUTH_CLIENT_ID", undefined);
  await accept(api.start(add), [503]);
  expect(requests).toHaveLength(0);
  mockOptionalEnv("GROK_OAUTH_CLIENT_ID", "test-client");
  const started = await fixture.start();
  expect(started).toStrictEqual({
    sessionToken: expect.any(String),
    verificationCode: code.user_code,
    browserUrl: code.verification_uri,
    expiresIn: 90,
    interval: 2,
  });
  expect(Object.fromEntries(requests[0] ?? [])).toStrictEqual({
    client_id: "test-client",
    scope: "openid email offline_access grok-cli:access",
  });
  const poll = { headers, body: { sessionToken: started.sessionToken } };
  await toggle(false);
  await accept(api.start(add), [404]);
  await accept(api.complete(poll), [200]);
  expect(polls).toHaveLength(0);
  mockNow(now() + 2000);
  const completed = await accept(api.complete(poll), [200]);
  expect(completed.body).toStrictEqual({ status: "complete" });
  await accept(api.complete(poll), [400]);
  expect(polls).toHaveLength(1);
  expect(Object.fromEntries(polls[0] ?? [])).toStrictEqual({
    client_id: "test-client",
    grant_type: "urn:ietf:params:oauth:grant-type:device_code",
    device_code: code.device_code,
  });
  expect(lookups).toStrictEqual(["Bearer test-access"]);
  const linked = await fixture.list();
  expect(linked).toMatchObject([
    {
      id: expect.any(String),
      modelProviderId: expect.any(String),
      type: "grok",
      framework: "grok",
      isActive: true,
      accountEmail: "first@example.com",
      needsReconnect: false,
      planType: null,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    },
  ]);
  expect(JSON.stringify(linked)).not.toMatch(
    /test-access|test-refresh|private-device-code/,
  );
  const installed = setupApp({
    context,
    routes: meThirdPartySubscriptionsListRoutes,
  })(thirdPartySubscriptionsMainContract);
  expect((await accept(installed.list({ headers }), [200])).body).toStrictEqual(
    {
      subscriptions: [],
    },
  );
});

test("mobile pickers follow the member catalog when additions close and the last account is removed", async () => {
  const fixture = setup();
  const v2 = setupApp({ context, routes: modelsV2Routes })(modelsV2Contract);
  const list = async (client: string, version?: string) => {
    const response = await accept(
      v2.list({
        headers,
        extraHeaders: {
          "X-Client-Type": client,
          ...(version && { "X-Client-Version": version }),
        },
      }),
      [200],
    );
    return response.body;
  };
  const android = () => {
    return list("Android", androidClientCompatibility.minimumSupportedVersion);
  };
  const ios = () => {
    return list("iOS", "0.159.0");
  };
  const before = await list("App");
  expect(before.models).toMatchObject([{ id: "auto" }]);
  await expect(android()).resolves.toStrictEqual(before);
  await expect(ios()).resolves.toStrictEqual(before);

  await fixture.toggle(true);
  await fixture.connect("mobile");
  const [account] = await fixture.list();
  if (!account) {
    throw new Error("Expected the connected Grok account");
  }
  const linked = await list("App");
  expect(linked.providerClis?.grok?.name).toBe("Grok");
  await fixture.toggle(false);
  await accept(fixture.api.start(add), [404]);
  await expect(android()).resolves.toStrictEqual(linked);
  await expect(ios()).resolves.toStrictEqual(linked);
  const previousIos = await list("iOS", "0.158.1");
  expect(previousIos.models).toStrictEqual(before.models);

  const bdd = createBddApi(context);
  const actor = bdd.user(fixture.member);
  bdd.authenticate(actor);
  const { token } = await createRunsApi(context).createCliToken(actor);
  const cli = await accept(
    v2.list({ headers: { authorization: `Bearer ${token}` } }),
    [200],
  );
  expect(cli.body).toStrictEqual(linked);
  const mcp = createMcpWebApi(context);
  const read = mcp.authorize(actor)({ scope: "user:org:read okou:chat:read" });
  expect((await mcp.call(read, "list_models")).structuredContent).toMatchObject(
    {
      models: linked.models.map(({ id }) => {
        return { model: id };
      }),
    },
  );

  await accept(
    fixture.accounts.delete({ headers, params: { id: account.id } }),
    [204],
  );
  await expect(fixture.list()).resolves.toStrictEqual([]);
  await expect(android()).resolves.toStrictEqual(before);
  await expect(ios()).resolves.toStrictEqual(before);
});

test("legacy model lists omit unpublished providers even with a linked account", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  await fixture.connect("preview");
  const model = "grok-4.7";
  const catalog = setupApp({ context, routes: modelCatalogRoutes })(
    modelCatalogContract,
  );
  const runModels = setupApp({ context, routes: runModelsRoutes })(
    runModelsMainContract,
  );
  const legacy = (await accept(catalog.get({ headers }), [200])).body;
  expect(legacy.models).not.toContainEqual(expect.objectContaining({ model }));
  expect(legacy.routes).not.toContainEqual(expect.objectContaining({ model }));
  const runs = (await accept(runModels.list({ headers }), [200])).body;
  expect(runs.models).not.toContainEqual(expect.objectContaining({ model }));
});

test("only a linked Grok account adds its models without changing the Claude preference", async () => {
  const fixture = setup();
  const actor = createBddApi(context).user({
    ...fixture.member,
    orgRole: "org:member",
  });
  await createRunsApi(context).connectClaudeSubscription(actor);
  const existing = "claude-fable-5-1";
  const preferences = setupApp({ context, routes: userModelPreferenceRoutes })(
    userModelPreferenceContract,
  );
  await accept(
    preferences.update({
      headers,
      body: {
        selectedModel: existing,
        serviceTier: null,
        modelSettingsPatch: { model: existing, effort: "high" },
      },
    }),
    [200],
  );
  const model = "grok-4.7";
  const web = setupApp({ context, routes: modelsV2Routes })(
    modelControlsContract,
  );
  const list = async () => {
    return (
      await accept(
        web.models({ headers, extraHeaders: { "X-Client-Type": "App" } }),
        [200],
      )
    ).body;
  };
  const models = await list();
  expect(models.models).not.toContainEqual(
    expect.objectContaining({ provider: "grok" }),
  );
  expect(models.providerClis).not.toHaveProperty("grok");
  expect(models.preference.selectedModel).toBe(existing);
  expect(models.preference.modelSettings).toStrictEqual({
    [existing]: { effort: "high" },
  });
  expect(models.models).toContainEqual(
    expect.objectContaining({ id: existing, provider: "claude" }),
  );
  await accept(
    preferences.update({
      headers,
      body: {
        selectedModel: model,
        serviceTier: null,
        modelSettingsPatch: { model, effort: "high" },
      },
    }),
    [400],
  );
  const chat = createChatFilesBddApi(context);
  await chat.requestCreateThread(actor, { model }, [400]);
  const current = (await list()).preference;
  expect(current).toStrictEqual(models.preference);

  const thread = await chat.createThread(actor, { model: null });
  await chat.requestUpdateThreadModelSelection(actor, thread.id, model, [400]);
  const metadata = await chat.readThreadMetadata(actor, thread.id);
  expect(metadata.selectedModel).toBe("auto");
  expect(metadata.modelSettings).toStrictEqual(current.modelSettings);
  const feed = await chat.requestThreadEvents(actor, {}, [200]);
  if (feed.status !== 200) {
    throw new Error("Expected the initial thread feed");
  }
  expect(feed.body.events).toContainEqual(
    expect.objectContaining({
      kind: "created",
      chatThreadId: thread.id,
      modelSettings: current.modelSettings,
    }),
  );

  await fixture.toggle(true);
  await fixture.connect("preview");
  await fixture.toggle(false);
  const [claude, grok] = await fixture.list();
  if (!claude || !grok) {
    throw new Error("Expected both subscriptions");
  }
  expect(claude.type).toBe("claude-code-oauth-token");
  expect(grok.type).toBe("grok");
  await accept(
    fixture.accounts.select({ headers, params: { id: claude.id }, body: {} }),
    [204],
  );
  await expect(fixture.list()).resolves.toMatchObject([
    { id: claude.id, isActive: true },
    { id: grok.id, isActive: true },
  ]);
  const installed = setupApp({
    context,
    routes: meThirdPartySubscriptionsListRoutes,
  })(thirdPartySubscriptionsMainContract);
  expect(
    (await accept(installed.list({ headers }), [200])).body.subscriptions,
  ).toMatchObject([{ id: claude.id }]);
  const linked = await list();
  const pinned = await readBuildTemplateCliVersions();
  expect(linked.providerClis?.grok).toStrictEqual({
    name: "Grok",
    version: pinned.grokVersion,
  });
  expect(linked.models).toContainEqual(
    expect.objectContaining({ id: existing, provider: "claude" }),
  );
  expect(linked.models).toContainEqual(
    expect.objectContaining({
      id: model,
      provider: "grok",
      tiers: ["priority"],
    }),
  );
  expect(linked.preference).toStrictEqual(current);
  await accept(
    fixture.accounts.delete({ headers, params: { id: grok.id } }),
    [204],
  );
  const disconnected = await list();
  expect(disconnected.preference).toStrictEqual(current);
  expect(disconnected.models).toStrictEqual(models.models);
  expect(disconnected.providerClis).toStrictEqual(models.providerClis);
});

test("keeps the Grok tier across a settings outage only for the same verified account", async () => {
  const fixture = setup();
  const subject = randomUUID();
  const requests: (string | null)[] = [];
  server.use(
    http.get(settingsUrl, ({ request }) => {
      requests.push(request.headers.get("authorization"));
      return requests.length === 1
        ? HttpResponse.json({
            subscription_tier: "supergrok",
            internal: "private-settings",
            config: { currentPeriod: { type: "WEEKLY" } },
          })
        : HttpResponse.json({ subscription_tier: "error" }, { status: 503 });
    }),
  );
  await fixture.toggle(true);
  await fixture.connect(subject);
  const [linked] = await fixture.list();
  if (!linked) {
    throw new Error("Expected a linked Grok account");
  }
  expect(linked).toMatchObject({
    planType: "supergrok",
    subscriptionUsage: null,
    subscriptionUsageCachedAt: null,
  });
  expect(JSON.stringify(linked)).not.toMatch(/private-settings|test-access/);
  await fixture.toggle(false);
  await fixture.connect(subject, linked.id);
  await expect(fixture.list()).resolves.toMatchObject([
    { id: linked.id, planType: "supergrok", needsReconnect: false },
  ]);
  await fixture.connect(randomUUID(), linked.id);
  await expect(fixture.list()).resolves.toMatchObject([
    { planType: null, needsReconnect: false },
  ]);
  expect(requests).toStrictEqual([
    "Bearer test-access",
    "Bearer test-access",
    "Bearer test-access",
  ]);
});

test("a late Grok settings response cannot undo a newer reconnect", async () => {
  const fixture = setup();
  const subject = randomUUID();
  const started = createDeferredPromise<void>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  server.use(
    http.get(
      settingsUrl,
      async () => {
        started.resolve();
        await release.promise;
        return HttpResponse.json({ subscription_tier: "stale" });
      },
      { once: true },
    ),
    http.get(settingsUrl, () => {
      return HttpResponse.json({ subscription_tier: "current" });
    }),
  );
  await fixture.toggle(true);
  const connecting = fixture.connect(subject);
  await started.promise;
  const [account] = await fixture.list();
  if (!account) {
    throw new Error("Expected a linked Grok account");
  }
  await fixture.connect(subject, account.id);
  release.resolve();
  await connecting;
  await expect(fixture.list()).resolves.toMatchObject([
    { id: account.id, planType: "current", subscriptionUsageCachedAt: null },
  ]);
});

function prepareGrokChat() {
  mockSecretKmsHttp();
  const fixture = setup();
  const runs = createChatEventsFixture(context);
  const actor = runs.bdd.user({ ...fixture.member, orgRole: "org:member" });
  runs.chatCallbacks.acceptChatObjectStorage();
  runs.api.acceptStorageDownloads();
  runs.api.acceptTelemetryIngest();
  runs.chatCallbacks.disableVapid();
  const owner = publicRunOwner(context, actor);
  async function provision() {
    await runs.api.configureRunnerGroup();
    await runs.api.grantProEntitlement(actor, { stripeTransport: "http" });
    await fixture.toggle(true);
    await fixture.connect(randomUUID());
    await fixture.toggle(false);
  }
  return { actor, fixture, runs, owner, provision };
}

async function startGrokUsageRun() {
  const { actor, fixture, runs, owner, provision } = prepareGrokChat();
  await provision();
  const [account] = await fixture.list();
  if (!account) {
    throw new Error("Expected a linked Grok account");
  }
  const { runId } = await runs.sendChatRun(actor, {
    model: "grok-4.7",
    prompt: "Check subscription",
  });
  const execution = await owner.executionInput(runId);
  const auth = { authorization: `Bearer ${execution.sandboxToken}` };
  const usage = setupApp({ context, routes: webhooksSubscriptionUsageRoutes })(
    webhookSubscriptionUsageContract,
  );
  const webhooks = createWebhookCallbackApi(context);
  const authorization = `Bearer ${execution.firewallToken}`;
  return {
    fixture,
    account,
    async report(body: object, observedAtMs = now(), accountId = account.id) {
      const response = await accept(
        usage.publish({
          headers: { authorization },
          body: {
            accountId,
            endpoint: "grok_usage",
            observedAtMs,
            httpStatus: 200,
            responseBody: JSON.stringify(body),
          },
        }),
        [200],
      );
      return response.body.status;
    },
    async throttle() {
      await accept(
        usage.publish({
          headers: { authorization, "x-upstream-retry-after": "600" },
          body: {
            accountId: account.id,
            endpoint: "grok_usage",
            observedAtMs: now(),
            httpStatus: 429,
          },
        }),
        [200],
      );
    },
    async heartbeat() {
      const response = await webhooks.requestAgentHeartbeat(
        { runId, checkSubscriptionUsage: true },
        auth,
        [200],
      );
      return response.body;
    },
    complete() {
      return runs.completeChatRunOk(runId, auth);
    },
  };
}

test("a Grok Run can end after settings without consuming a quota refresh", async () => {
  const { fixture, report, heartbeat, complete } = await startGrokUsageRun();
  await expect(report({ subscription_tier: "supergrok" })).resolves.toBe(
    "published",
  );
  await expect(heartbeat()).resolves.toStrictEqual({
    ok: true,
    fetchSubscriptionUsage: true,
  });
  await complete();
  await expect(fixture.list()).resolves.toMatchObject([
    {
      planType: "supergrok",
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    },
  ]);
});

test("receiving a Grok tier preserves the quota backoff deadline", async () => {
  const { report, heartbeat, throttle } = await startGrokUsageRun();
  const base = now();
  await throttle();
  mockNow(base + 599_999);
  await expect(report({ subscription_tier: "supergrok" })).resolves.toBe(
    "published",
  );
  await expect(heartbeat()).resolves.toStrictEqual({ ok: true });
  mockNow(base + 600_000);
  await expect(heartbeat()).resolves.toStrictEqual({
    ok: true,
    fetchSubscriptionUsage: true,
  });
});

test("orders Grok plans and credits independently and keeps the original refresh deadline", async () => {
  const { fixture, report, heartbeat } = await startGrokUsageRun();
  const base = now();
  const end = new Date(base + 86_400_000).toISOString();
  const config = {
    creditUsagePercent: 42.5,
    currentPeriod: { type: "WEEKLY", end },
  };
  mockNow(base + 3000);
  await expect(
    report({ subscription_tier: "initial" }, base + 1000),
  ).resolves.toBe("published");
  await expect(report({ config })).resolves.toBe("published");
  const quota = {
    subscriptionUsageCachedAt: new Date(base + 3000).toISOString(),
    subscriptionUsage: { weekly: { remainingPercent: 57.5 } },
    subscriptionNextResetAt: end,
    subscriptionResetPeriod: "weekly",
  };
  await expect(fixture.list()).resolves.toMatchObject([
    { ...quota, planType: "initial" },
  ]);
  await expect(
    report({ subscription_tier: "changed" }, base + 2000),
  ).resolves.toBe("published");
  await expect(
    report({ subscription_tier: "older" }, base + 1000),
  ).resolves.toBe("ignored");
  await expect(fixture.list()).resolves.toMatchObject([
    { ...quota, planType: "changed" },
  ]);
  mockNow(base + 10_000);
  await expect(report({ subscription_tier: "next", config: {} })).resolves.toBe(
    "published",
  );
  await expect(fixture.list()).resolves.toMatchObject([
    { ...quota, planType: "next" },
  ]);
  mockNow(base + 302_999);
  await expect(heartbeat()).resolves.toStrictEqual({ ok: true });
  mockNow(base + 303_000);
  await expect(heartbeat()).resolves.toStrictEqual({
    ok: true,
    fetchSubscriptionUsage: true,
  });
  await expect(
    report(
      {
        subscription_tier: "old",
        config: { ...config, creditUsagePercent: 80 },
      },
      base + 9000,
    ),
  ).resolves.toBe("published");
  await expect(fixture.list()).resolves.toMatchObject([
    {
      planType: "next",
      subscriptionUsage: { weekly: { remainingPercent: 20 } },
    },
  ]);
  await expect(report({ subscription_tier: "  ", config })).resolves.toBe(
    "published",
  );
  await expect(fixture.list()).resolves.toMatchObject([
    {
      planType: "next",
      subscriptionUsage: { weekly: { remainingPercent: 57.5 } },
    },
  ]);
});

test("a Grok Run updates only its captured account across switches and reconnects", async () => {
  const { fixture, report, account } = await startGrokUsageRun();
  await fixture.toggle(true);
  await fixture.connect(randomUUID());
  const [, other] = await fixture.list();
  if (!other) {
    throw new Error("Expected a second Grok account");
  }
  await accept(
    fixture.accounts.select({ headers, params: { id: other.id }, body: {} }),
    [204],
  );
  const tier = { subscription_tier: "captured" };
  await expect(report(tier, now(), other.id)).resolves.toBe("ignored");
  await expect(report(tier)).resolves.toBe("published");
  await expect(fixture.list()).resolves.toMatchObject([
    { id: other.id, planType: null },
    { id: account.id, planType: "captured" },
  ]);
  await fixture.connect(randomUUID(), account.id);
  await expect(report({ subscription_tier: "late" })).resolves.toBe("ignored");
  await expect(fixture.list()).resolves.toMatchObject([
    { planType: null },
    { planType: null },
  ]);
});

test("uses native Grok search only while paid web search is disabled", async () => {
  const { actor, runs, owner, provision } = prepareGrokChat();
  await owner.run(async () => {
    await provision();
    await setPaidToolDisabled(context, actor, "image-generation", true);
    await setPaidToolDisabled(context, actor, "web-search", true);
    const first = await runs.sendChatRun(actor, {
      model: "grok-4.7",
      prompt: "Search with my subscription",
    });
    const native = await owner.executionInput(first.runId);
    expect(native.cliAgentType).toBe("grok");
    expect(native.disallowedTools).not.toContain("WebSearch");
    expect(native.appendSystemPrompt).not.toContain(
      "okou data tools --family web-search",
    );
    expect(
      JSON.parse(
        native.platformEnvironment[DISABLED_PAID_TOOLS_ENV_VAR] ?? "[]",
      ),
    ).toStrictEqual(["image-generation", "web-search"]);
    expect(
      native.platformEnvironment[ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR],
    ).toBe("true");
    expect(
      native.platformEnvironment[ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR],
    ).toBe("true");
    await runs.completeChatRunOk(first.runId, {
      authorization: `Bearer ${native.sandboxToken}`,
    });

    await setPaidToolDisabled(context, actor, "web-search", false);
    const second = await runs.sendChatRun(actor, {
      threadId: first.threadId,
      prompt: "Search again with paid search enabled",
    });
    const paid = await owner.executionInput(second.runId);
    expect(paid.cliAgentType).toBe("grok");
    expect(paid.appendSystemPrompt).toContain(
      "okou data tools --family web-search",
    );
    expect(
      paid.platformEnvironment[ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR],
    ).toBeUndefined();
    expect(
      JSON.parse(paid.platformEnvironment[DISABLED_PAID_TOOLS_ENV_VAR] ?? "[]"),
    ).toStrictEqual(["image-generation"]);
    await runs.completeChatRunOk(second.runId, {
      authorization: `Bearer ${paid.sandboxToken}`,
    });
  });
});

test("closing Grok sign-in preserves Fast defaults and per-chat speed on the same account", async () => {
  const { actor, fixture, runs, owner, provision } = prepareGrokChat();
  await owner.run(async () => {
    await provision();
    const [account] = await fixture.list();
    if (!account) {
      throw new Error("Expected a linked Grok account");
    }
    await accept(fixture.api.start(add), [404]);
    const preferences = setupApp({
      context,
      routes: userModelPreferenceRoutes,
    })(userModelPreferenceContract);
    const model = "grok-4.7";
    await accept(
      preferences.update({
        headers,
        body: {
          selectedModel: model,
          serviceTier: "priority",
          modelSettingsPatch: { model, effort: "xhigh" },
        },
      }),
      [200],
    );
    for (const selectedModel of [
      "grok-4.6",
      "grok-4.5",
      "grok-4.7-build-fast",
    ]) {
      await accept(
        preferences.update({
          headers,
          body: { selectedModel, serviceTier: "priority" },
        }),
        [400],
      );
    }
    const threads = setupApp({ context, routes: chatThreadCreateRoutes })(
      chatThreadsContract,
    );
    const thread = (await accept(threads.create({ headers, body: {} }), [201]))
      .body;
    expect(thread).toMatchObject({
      selectedModel: model,
      serviceTier: "priority",
    });
    const chat = createChatFilesBddApi(context);
    for (const id of ["grok-4.6", "grok-4.5"]) {
      await chat.requestUpdateThreadModelSelection(
        actor,
        thread.id,
        id,
        [400],
        { codexServiceTier: "fast" },
      );
    }
    await chat.requestUpdateThreadModelSelection(
      actor,
      thread.id,
      model,
      [400],
      { codexServiceTier: "ultrafast" },
    );

    const first = await runs.sendChatRun(actor, {
      threadId: thread.id,
      prompt: "Use my saved settings",
    });
    const fast = await owner.executionInput(first.runId);
    expect(fast.cliAgentType).toBe("grok");
    expect(fast.platformEnvironment.OKOU_GROK_MODEL).toBe(
      "grok-4.7-build-fast",
    );
    expect(fast.platformEnvironment.OKOU_REASONING_EFFORT).toBe("xhigh");
    expect(fast.platformEnvironment.OKOU_CODEX_SERVICE_TIER).toBeUndefined();
    expect(fast.subscriptionUsageIdentity).toMatchObject({
      providerType: "grok",
      accountId: account.id,
      userId: actor.userId,
    });
    await runs.completeChatRunOk(first.runId, {
      authorization: `Bearer ${fast.sandboxToken}`,
    });

    await chat.requestUpdateThreadModelSelection(
      actor,
      thread.id,
      model,
      [204],
      { codexServiceTier: null },
    );
    const second = await runs.sendChatRun(actor, {
      threadId: thread.id,
      prompt: "Continue at standard speed",
    });
    const standard = await owner.executionInput(second.runId);
    expect(standard.platformEnvironment.OKOU_GROK_MODEL).toBe(model);
    expect(standard.platformEnvironment.OKOU_REASONING_EFFORT).toBe("xhigh");
    expect(standard.subscriptionUsageIdentity).toStrictEqual(
      fast.subscriptionUsageIdentity,
    );
    await runs.completeChatRunOk(second.runId, {
      authorization: `Bearer ${standard.sandboxToken}`,
    });
  });
});

test("enables native Grok media only while paid image generation is disabled", async () => {
  const { actor, runs, owner, provision } = prepareGrokChat();
  await owner.run(async () => {
    await provision();
    await setPaidToolDisabled(context, actor, "image-generation", true);
    const first = await runs.sendChatRun(actor, {
      model: "grok-4.7",
      prompt: "Create a landscape",
    });
    const native = await owner.executionInput(first.runId);
    expect(native.cliAgentType).toBe("grok");
    expect(
      JSON.parse(
        native.platformEnvironment[DISABLED_PAID_TOOLS_ENV_VAR] ?? "[]",
      ),
    ).toStrictEqual(["image-generation"]);
    expect(
      native.platformEnvironment[ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR],
    ).toBe("true");
    expect(
      native.platformEnvironment[ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR],
    ).toBeUndefined();
    expect(native.appendSystemPrompt).not.toContain("# Built-in image model");
    await runs.completeChatRunOk(first.runId, {
      authorization: `Bearer ${native.sandboxToken}`,
    });

    await setPaidToolDisabled(context, actor, "image-generation", false);
    const second = await runs.sendChatRun(actor, {
      threadId: first.threadId,
      prompt: "Create another landscape",
    });
    const paid = await owner.executionInput(second.runId);
    expect(paid.cliAgentType).toBe("grok");
    expect(
      paid.platformEnvironment[ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR],
    ).toBeUndefined();
    expect(paid.appendSystemPrompt).toContain("# Built-in image model");
    await runs.completeChatRunOk(second.runId, {
      authorization: `Bearer ${paid.sandboxToken}`,
    });
  });
});

test("grok-device-auth-002 preserves slow_down across polls and ends denied sessions", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  fixture.upstream.errors.push(
    "authorization_pending",
    "slow_down",
    "authorization_pending",
    "access_denied",
  );
  const { sessionToken } = await fixture.start();
  const poll = { headers, body: { sessionToken } };
  for (const [advance, interval] of [
    [2, 2],
    [2, 7],
    [1, 6],
    [6, 7],
  ] as const) {
    mockNow(now() + advance * 1000);
    const result = await accept(fixture.api.complete(poll), [200]);
    expect(result.body).toStrictEqual({ status: "pending", interval });
  }
  mockNow(now() + 7000);
  const denied = await accept(fixture.api.complete(poll), [400]);
  expect(denied.body.error).toStrictEqual({
    code: "GROK_SIGN_IN_DENIED",
    message: "Grok sign-in was denied",
  });
  await accept(fixture.api.complete(poll), [400]);
  expect(fixture.polls).toHaveLength(4);
  await expect(fixture.list()).resolves.toStrictEqual([]);
});

test("grok-device-auth-003 keeps accounts manageable when off and rejects malformed identities", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  await fixture.connect("first");
  await fixture.connect("second");
  await fixture.connect("first");
  const accounts = await fixture.list();
  expect(accounts).toHaveLength(2);
  const first = accounts?.[0];
  const second = accounts?.[1];
  if (!first || !second) {
    throw new Error("Expected two accounts");
  }
  const { orgId, userId } = fixture.member;
  for (const other of [
    { orgId, userId: `user_${randomUUID()}` },
    { userId, orgId: `org_${randomUUID()}` },
  ]) {
    createRouteMocks(context).clerk.session(other.userId, other.orgId);
    await expect(fixture.list()).resolves.toStrictEqual([]);
    await accept(
      fixture.accounts.select({ headers, params: { id: second.id }, body: {} }),
      [409],
    );
  }
  createRouteMocks(context).clerk.session(userId, orgId);
  await fixture.toggle(false);
  await accept(
    fixture.accounts.select({ headers, params: { id: second.id }, body: {} }),
    [204],
  );
  const selected = await fixture.list();
  expect(selected).toMatchObject([
    { id: second.id, isActive: true },
    { id: first.id, isActive: false },
  ]);
  const { sessionToken } = await fixture.start(second.id);
  fixture.upstream.subject = "second ";
  mockNow(now() + 2000);
  await accept(
    fixture.api.complete({ headers, body: { sessionToken } }),
    [503],
  );
  await expect(fixture.list()).resolves.toStrictEqual(selected);
  await fixture.connect("second", second.id);
  await expect(fixture.list()).resolves.toMatchObject(
    selected.map(({ id, isActive }) => {
      return { id, isActive };
    }),
  );
  const publications = captureAblyPublications(context);
  await accept(
    fixture.accounts.delete({ headers, params: { id: second.id } }),
    [204],
  );
  await expect(fixture.list()).resolves.toMatchObject([
    { id: first.id, isActive: true },
  ]);
  expect(publications).toStrictEqual([
    {
      channel: `user-org:${fixture.member.userId}:${fixture.member.orgId}:member`,
      name: "runModelsChanged",
    },
  ]);
  await accept(
    fixture.api.start({
      headers,
      body: {
        scope: "personal",
        mode: "reconnect",
        modelProviderId: second.id,
      },
    }),
    [400],
  );
});

test("grok-device-auth-011 reconnects to a new identity or reuses a connected account", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  await fixture.connect("first");
  await fixture.connect("second");
  const [first, second] = await fixture.list();
  if (!first || !second) {
    throw new Error("Expected two accounts");
  }

  await fixture.toggle(false);
  await fixture.connect("third", second.id);
  const accounts = await fixture.list();
  expect(accounts).toMatchObject([
    first,
    { accountEmail: "third@example.com", isActive: false },
  ]);
  const replacement = accounts?.[1];
  expect(replacement?.id).not.toBe(second.id);

  await fixture.connect("third", first.id);
  await expect(fixture.list()).resolves.toMatchObject([
    { id: replacement?.id, isActive: true },
  ]);
});

test("device sign-in rejects a reconnect to another provider before creating a session", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  await fixture.connect("member");
  const [account] = await fixture.list();
  if (!account) {
    throw new Error("Expected a connected account");
  }
  const clients = setupApp({
    context,
    routes: [
      ...antigravityDeviceAuthRoutes,
      ...claudeCodeDeviceAuthRoutes,
      ...codexDeviceAuthRoutes,
    ],
  });
  const body = {
    mode: "reconnect",
    modelProviderId: account.id,
    scope: "personal",
  } as const;
  await accept(
    clients(antigravityDeviceAuthContract).start({
      headers,
      body: { mode: body.mode, modelProviderId: body.modelProviderId },
    }),
    [400],
  );
  await accept(
    clients(claudeCodeDeviceAuthContract).start({ headers, body }),
    [400],
  );
  await accept(
    clients(codexDeviceAuthContract).start({ headers, body }),
    [400],
  );
  const { sessionToken } = await fixture.start(account.id);
  await accept(
    fixture.accounts.delete({ headers, params: { id: account.id } }),
    [204],
  );
  mockNow(now() + 2000);
  await accept(
    fixture.api.complete({ headers, body: { sessionToken } }),
    [404],
  );
  await expect(fixture.list()).resolves.toStrictEqual([]);
});

test("grok-device-auth-004 isolates pending approvals by user and workspace and enforces cancel and provider expiry", async () => {
  const fixture = setup();
  const { api, member } = fixture;
  await fixture.toggle(true);
  const { sessionToken } = await fixture.start();
  const poll = { headers, body: { sessionToken } };
  mockNow(now() + 2000);
  const { clerk } = createRouteMocks(context);
  clerk.session(`user_${randomUUID()}`, member.orgId);
  await accept(api.complete(poll), [404]);
  clerk.session(member.userId, `org_${randomUUID()}`);
  await accept(api.cancel(poll), [404]);
  clerk.session(member.userId, member.orgId);
  await accept(api.cancel(poll), [200]);
  await accept(api.complete(poll), [400]);
  const next = await fixture.start();
  mockNow(now() + 90_000);
  const expired = await accept(
    api.complete({ headers, body: { sessionToken: next.sessionToken } }),
    [400],
  );
  expect(expired.body.error.code).toBe("GROK_SIGN_IN_EXPIRED");
  expect(fixture.polls).toHaveLength(0);
});

test("grok-device-auth-005 rejects an untrusted verification site and malformed identity without exposing provider errors", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  server.use(
    http.post(
      issuer + "/device/code",
      () => {
        return HttpResponse.json({
          ...code,
          verification_uri: "https://x.ai.example.com/device",
        });
      },
      { once: true },
    ),
  );
  await accept(fixture.api.start(add), [503]);
  const { sessionToken } = await fixture.start();
  server.use(
    http.get(issuer + "/userinfo", () => {
      return HttpResponse.json({
        email: "other@example.com",
        details: "provider details",
      });
    }),
  );
  mockNow(now() + 2000);
  const result = await accept(
    fixture.api.complete({ headers, body: { sessionToken } }),
    [503],
  );
  expect(result.body.error.message).toBe("Grok sign-in failed");
  await expect(fixture.list()).resolves.toStrictEqual([]);
});

test("grok-device-auth-006 cancellation during the token request prevents publication and a second exchange", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  const { sessionToken } = await fixture.start();
  const started = createDeferredPromise<void>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  server.use(
    http.post(
      issuer + "/token",
      async () => {
        started.resolve();
        await release.promise;
        return HttpResponse.json(tokens);
      },
      { once: true },
    ),
  );
  const poll = { headers, body: { sessionToken } };
  mockNow(now() + 2000);
  const completing = accept(fixture.api.complete(poll), [503]);
  await started.promise;
  await accept(fixture.api.complete(poll), [400]);
  await accept(fixture.api.cancel(poll), [200]);
  release.resolve();
  await completing;
  expect(fixture.polls).toHaveLength(0);
  await expect(fixture.list()).resolves.toStrictEqual([]);
});

test("grok-device-auth-007 uses the standard poll interval and recognizes early issuer expiry", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  server.use(
    http.post(issuer + "/device/code", () => {
      return HttpResponse.json({ ...code, interval: undefined });
    }),
  );
  fixture.upstream.errors.push("expired_token");
  const { sessionToken, interval } = await fixture.start();
  expect(interval).toBe(5);
  mockNow(now() + 5000);
  const expired = await accept(
    fixture.api.complete({ headers, body: { sessionToken } }),
    [400],
  );
  expect(expired.body.error.code).toBe("GROK_SIGN_IN_EXPIRED");
  await expect(fixture.list()).resolves.toStrictEqual([]);
});

test("grok-device-auth-008 displays the verified subject instead of an unverified email", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  server.use(
    http.get(issuer + "/userinfo", () => {
      return HttpResponse.json({
        sub: fixture.upstream.subject,
        email: "unverified@example.com",
        email_verified: false,
      });
    }),
  );
  await fixture.connect("verified-subject");
  await expect(fixture.list()).resolves.toMatchObject([
    {
      id: expect.any(String),
      isActive: true,
      accountEmail: null,
      accountLabel: "verified-subject",
      needsReconnect: false,
      planType: null,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    },
  ]);
});

test("grok-device-auth-009 isolates an existing grant by member and workspace", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  await fixture.connect("owner");
  await fixture.toggle(false);
  const original = await fixture.list();
  const account = original[0];
  if (!account) {
    throw new Error("Expected the connected Grok account");
  }
  const { api, member } = fixture;
  const { clerk } = createRouteMocks(context);
  for (const [userId, orgId] of [
    [`user_${randomUUID()}`, member.orgId],
    [member.userId, `org_${randomUUID()}`],
  ] as const) {
    clerk.session(userId, orgId);
    await expect(fixture.list()).resolves.toStrictEqual([]);
    await accept(
      api.start({
        headers,
        body: {
          scope: "personal",
          mode: "reconnect",
          modelProviderId: account.id,
        },
      }),
      [400],
    );
    await accept(
      fixture.accounts.select({
        headers,
        params: { id: account.id },
        body: {},
      }),
      [409],
    );
    await accept(
      fixture.accounts.delete({ headers, params: { id: account.id } }),
      [404],
    );
  }
  const bdd = createBddApi(context);
  const owner = bdd.user(member);
  bdd.authenticate(owner);
  await expect(fixture.list()).resolves.toStrictEqual(original);
  const { token } = await createRunsApi(context).createCliToken(owner);
  const cli = { authorization: `Bearer ${token}` };
  await expect(fixture.list(cli.authorization)).resolves.toStrictEqual(
    original,
  );
  await accept(
    fixture.accounts.select({
      headers: cli,
      params: { id: account.id },
      body: {},
    }),
    [403],
  );
  await accept(
    fixture.accounts.delete({ headers: cli, params: { id: account.id } }),
    [404],
  );
  await accept(
    fixture.accounts.activate({
      headers,
      params: { id: account.id },
      body: {},
    }),
    [404],
  );
  await expect(fixture.list()).resolves.toStrictEqual(original);
  expect(fixture.requests).toHaveLength(1);
});

test("the CLI reads and switches only the member's exact Grok account while sign-in is off", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  await fixture.connect("first");
  await fixture.connect("second");
  await fixture.toggle(false);
  const [first, second] = await fixture.list();
  if (!first || !second) {
    throw new Error("Expected two Grok accounts");
  }
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const controls = setupApp({
    context,
    routes: [...meModelProviderAccountRoutes, ...modelsV2Routes],
  })(modelControlsContract);
  async function cliHeaders(member: typeof fixture.member) {
    const actor = bdd.user(member);
    bdd.authenticate(actor);
    const { token } = await runs.createCliToken(actor);
    return { authorization: `Bearer ${token}` };
  }

  const { userId, orgId } = fixture.member;
  for (const other of [
    { userId: `user_${randomUUID()}`, orgId },
    { userId, orgId: `org_${randomUUID()}` },
  ]) {
    const cli = await cliHeaders(other);
    await expect(fixture.list(cli.authorization)).resolves.toStrictEqual([]);
    const catalog = await accept(controls.models({ headers: cli }), [200]);
    expect(catalog.body.models).toMatchObject([{ id: "auto" }]);
    expect(catalog.body.providerClis).not.toHaveProperty("grok");
    for (const id of [second.id, randomUUID()]) {
      await accept(controls.get({ headers: cli, params: { id } }), [404]);
      await accept(
        controls.activate({ headers: cli, params: { id }, body: {} }),
        [404],
      );
    }
  }
  const cli = await cliHeaders(fixture.member);
  const request = { headers: cli, params: { id: second.id } };
  expect((await accept(controls.get(request), [200])).body).toStrictEqual(
    second,
  );
  const active = (
    await accept(controls.activate({ ...request, body: {} }), [200])
  ).body;
  expect(active).toMatchObject({
    id: second.id,
    type: "grok",
    isActive: true,
    subscriptionUsage: null,
    subscriptionResetSupported: false,
  });
  expect(JSON.stringify(active)).not.toMatch(
    /test-access|test-refresh|private-device-code/,
  );
  await expect(fixture.list(cli.authorization)).resolves.toMatchObject([
    { id: second.id, isActive: true },
    { id: first.id, isActive: false },
  ]);
  const catalog = await accept(controls.models({ headers: cli }), [200]);
  expect(catalog.body.models).toMatchObject([
    { id: "auto" },
    { id: "grok-4.7", tiers: ["priority"] },
    { id: "grok-4.6" },
    { id: "grok-4.5" },
  ]);
  for (const model of catalog.body.models.slice(1)) {
    expect(model.fastMultiplier).toBeUndefined();
    if (model.id !== "grok-4.7") {
      expect(model.tiers).toBeUndefined();
    }
  }
});

test("scoped MCP lists linked Grok models and accounts after sign-in is turned off", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  await fixture.connect("member");
  await fixture.toggle(false);
  const accounts = await fixture.list();
  const mcp = createMcpWebApi(context);
  const issueToken = mcp.authorize(createBddApi(context).user(fixture.member));
  const readAccounts = issueToken({
    scope: "user:org:read okou:subscription:read",
  });
  const readModels = issueToken({ scope: "user:org:read okou:chat:read" });
  const listed = await mcp.call(readAccounts, "list_subscriptions");
  expect(listed.structuredContent).toStrictEqual({ subscriptions: accounts });
  expect(JSON.stringify(listed)).not.toMatch(
    /test-access|test-refresh|private-device-code/,
  );
  const models = await mcp.call(readModels, "list_models");
  expect(models.structuredContent).toMatchObject({
    models: [
      { model: "auto" },
      {
        model: "grok-4.7",
        subscriptionOptions: {
          efforts: ["low", "medium", "high", "xhigh"],
          serviceTier: "priority",
        },
      },
      {
        model: "grok-4.6",
        subscriptionOptions: {
          efforts: ["low", "medium", "high", "xhigh"],
          serviceTier: null,
        },
      },
      {
        model: "grok-4.5",
        subscriptionOptions: {
          efforts: ["low", "medium", "high"],
          serviceTier: null,
        },
      },
    ],
  });
  await expect(
    mcp.rpc(readModels, "tools/call", {
      name: "list_subscriptions",
      arguments: {},
    }),
  ).resolves.toHaveProperty("error");
  await expect(
    mcp.rpc(readAccounts, "tools/call", { name: "list_models", arguments: {} }),
  ).resolves.toHaveProperty("error");
});

test("grok-device-auth-010 distinguishes malformed scope from missing CLI access", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  for (const [scope, status] of [
    ["openid\tgrok-cli:access", 503],
    ["openid email", 400],
  ] as const) {
    server.use(
      http.post(
        issuer + "/token",
        () => {
          return HttpResponse.json({ ...tokens, scope });
        },
        { once: true },
      ),
    );
    const { sessionToken, interval } = await fixture.start();
    mockNow(now() + interval * 1000);
    await accept(fixture.api.complete({ headers, body: { sessionToken } }), [
      status,
    ]);
  }
  await expect(fixture.list()).resolves.toStrictEqual([]);
});
