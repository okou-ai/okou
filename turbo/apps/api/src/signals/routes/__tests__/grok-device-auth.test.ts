import { randomUUID } from "node:crypto";
import { grokDeviceAuthContract } from "@okouai/api-contracts/contracts/grok-device-auth";
import { modelCatalogContract } from "@okouai/api-contracts/contracts/model-catalog";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { createDeferredPromise } from "../../utils";
import { grokDeviceAuthRoutes } from "../model-provider-device-auth";
import { modelCatalogRoutes } from "../model-catalog";
import { modelsV2Routes } from "../models";
import { runModelsRoutes } from "../run-models";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { captureAblyPublications } from "./helpers/ably-publications";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const add = { headers, body: { scope: "personal", mode: "add" } } as const;
const issuer = "https://auth.x.ai/oauth2";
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
    routes: meThirdPartySubscriptionsListRoutes,
  })(thirdPartySubscriptionsMainContract);
  const requests: URLSearchParams[] = [];
  const polls: URLSearchParams[] = [];
  const lookups: (string | null)[] = [];
  const upstream = { subject: "first", errors: [] as string[] };
  server.use(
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
      return result.body;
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
  await expect(fixture.list()).resolves.toStrictEqual({
    subscriptions: [],
    grokAccounts: [
      {
        id: expect.any(String),
        isActive: true,
        label: "first@example.com",
        needsReconnect: false,
        planType: null,
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
      },
    ],
  });
  const models = setupApp({ context, routes: meModelProvidersListRoutes })(
    personalModelProvidersMainContract,
  );
  expect((await accept(models.list({ headers }), [200])).body).toStrictEqual({
    modelProviders: [],
  });
});

test("a linked Grok account leaves other subscriptions usable while its route is unavailable", async () => {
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
  await fixture.toggle(true);
  await fixture.connect("preview");
  const model = "grok-4.7";
  const v2 = setupApp({ context, routes: modelsV2Routes })(modelsV2Contract);
  const catalog = setupApp({ context, routes: modelCatalogRoutes })(
    modelCatalogContract,
  );
  const runModels = setupApp({ context, routes: runModelsRoutes })(
    runModelsMainContract,
  );
  const models = (await accept(v2.list({ headers }), [200])).body;
  expect(models.preference.selectedModel).toBe(existing);
  expect(models.preference.modelSettings).toStrictEqual({
    [existing]: { effort: "high" },
  });
  expect(models.models).toContainEqual(
    expect.objectContaining({ id: existing, provider: "claude" }),
  );
  expect(models.providerClis).not.toHaveProperty("grok");
  expect(models.models).not.toContainEqual(
    expect.objectContaining({ provider: "grok" }),
  );
  const legacy = (await accept(catalog.get({ headers }), [200])).body;
  expect(legacy.models).not.toContainEqual(expect.objectContaining({ model }));
  expect(legacy.routes).not.toContainEqual(expect.objectContaining({ model }));
  const runs = (await accept(runModels.list({ headers }), [200])).body;
  expect(runs.models).not.toContainEqual(expect.objectContaining({ model }));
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
  const current = (await accept(v2.list({ headers }), [200])).body.preference;
  expect(current).toStrictEqual(models.preference);

  const thread = await chat.createThread(actor, { model: null });
  const metadata = await chat.readThreadMetadata(actor, thread.id);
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

  const account = (await fixture.list()).grokAccounts?.[0];
  if (!account) {
    throw new Error("Expected a linked Grok account");
  }
  await accept(
    fixture.api.disconnect({ headers, params: { id: account.id } }),
    [204],
  );
  expect(
    (await accept(v2.list({ headers }), [200])).body.preference,
  ).toStrictEqual(current);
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
  await expect(fixture.list()).resolves.toStrictEqual({ subscriptions: [] });
});

test("grok-device-auth-003 keeps accounts manageable when off and rejects malformed identities", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  await fixture.connect("first");
  await fixture.connect("second");
  await fixture.connect("first");
  const accounts = (await fixture.list()).grokAccounts;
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
    expect((await fixture.list()).grokAccounts).toBeUndefined();
    await accept(
      fixture.api.activate({ headers, params: { id: second.id }, body: {} }),
      [404],
    );
  }
  createRouteMocks(context).clerk.session(userId, orgId);
  await fixture.toggle(false);
  await accept(
    fixture.api.activate({ headers, params: { id: second.id }, body: {} }),
    [204],
  );
  const selected = (await fixture.list()).grokAccounts;
  expect(selected).toStrictEqual([
    { ...second, isActive: true },
    { ...first, isActive: false },
  ]);
  const { sessionToken } = await fixture.start(second.id);
  fixture.upstream.subject = "second ";
  mockNow(now() + 2000);
  await accept(
    fixture.api.complete({ headers, body: { sessionToken } }),
    [503],
  );
  expect((await fixture.list()).grokAccounts).toStrictEqual(selected);
  await fixture.connect("second", second.id);
  expect((await fixture.list()).grokAccounts).toStrictEqual(selected);
  const publications = captureAblyPublications(context);
  await accept(
    fixture.api.disconnect({ headers, params: { id: second.id } }),
    [204],
  );
  expect((await fixture.list()).grokAccounts).toStrictEqual([first]);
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
    [404],
  );
});

test("grok-device-auth-011 reconnects to a new identity or reuses a connected account", async () => {
  const fixture = setup();
  await fixture.toggle(true);
  await fixture.connect("first");
  await fixture.connect("second");
  const [first, second] = (await fixture.list()).grokAccounts ?? [];
  if (!first || !second) {
    throw new Error("Expected two accounts");
  }

  await fixture.toggle(false);
  await fixture.connect("third", second.id);
  const accounts = (await fixture.list()).grokAccounts;
  expect(accounts).toMatchObject([
    first,
    { label: "third@example.com", isActive: false },
  ]);
  const replacement = accounts?.[1];
  expect(replacement?.id).not.toBe(second.id);

  await fixture.connect("third", first.id);
  expect((await fixture.list()).grokAccounts).toStrictEqual([
    { ...replacement, isActive: true },
  ]);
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
  await expect(fixture.list()).resolves.toStrictEqual({ subscriptions: [] });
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
  await expect(fixture.list()).resolves.toStrictEqual({ subscriptions: [] });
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
  await expect(fixture.list()).resolves.toStrictEqual({ subscriptions: [] });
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
  expect((await fixture.list()).grokAccounts).toStrictEqual([
    {
      id: expect.any(String),
      isActive: true,
      label: "verified-subject",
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
  const account = original.grokAccounts?.[0];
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
    await expect(fixture.list()).resolves.toStrictEqual({ subscriptions: [] });
    await accept(
      api.start({
        headers,
        body: {
          scope: "personal",
          mode: "reconnect",
          modelProviderId: account.id,
        },
      }),
      [404],
    );
    await accept(
      api.activate({ headers, params: { id: account.id }, body: {} }),
      [404],
    );
    await accept(
      api.disconnect({ headers, params: { id: account.id } }),
      [404],
    );
  }
  const bdd = createBddApi(context);
  const owner = bdd.user(member);
  bdd.authenticate(owner);
  await expect(fixture.list()).resolves.toStrictEqual(original);
  const { token } = await createRunsApi(context).createCliToken(owner);
  await expect(fixture.list(`Bearer ${token}`)).resolves.toStrictEqual({
    subscriptions: [],
  });
  expect(fixture.requests).toHaveLength(1);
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
  await expect(fixture.list()).resolves.toStrictEqual({ subscriptions: [] });
});
