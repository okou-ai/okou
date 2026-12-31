import { chatActionsRoutes } from "../chat-actions";
import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { createHash, randomBytes, randomUUID } from "node:crypto";
import { describe, expect, it, test } from "vitest";
import { http, HttpResponse } from "msw";
import {
  connectorOAuthCompletionContract,
  type ConnectorOAuthReturnTarget,
  type ConnectorOAuthCompletionRequest,
} from "@okouai/api-contracts/contracts/connector-oauth-completion";
import {
  connectorAccountsContract,
  type ConnectorAccountMutationIntent,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import {
  builtinConnectorAutomaticContract,
  builtinConnectorOauthStartContract,
  builtinConnectorOpenIdStartContract,
} from "@okouai/api-contracts/contracts/connectors";
import { builtinConnectorsSlugCallbackContract } from "@okouai/api-contracts/contracts/connectors-slug-callback";
import { customConnectorOAuth2Contract } from "@okouai/api-contracts/contracts/custom-connectors";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { connectorAccountRoutes } from "../connector-accounts";
import { connectorOAuthCompletionRoutes } from "../connector-oauth-completion";
import { builtinConnectorsRoutes } from "../connectors";
import { builtinConnectorsAutomaticRoutes } from "../connectors-automatic";
import { builtinConnectorsSlugCallbackRoutes } from "../connectors-slug-callback";
import { customConnectorOAuth2Routes } from "../custom-connectors-oauth2";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockGitHubConnectorOAuth,
  mockAutomaticMcpOAuthProvider,
  mockCustomConnectorOAuth2Provider,
} from "./helpers/api-bdd-connectors";
import { automaticMcpCatalogFixture } from "./helpers/connector-automatic-catalog";

const context = testContext();
const actions = setupApp({ context, routes: chatActionsRoutes })(
  chatActionsContract,
);
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const origin = "https://app.okou.ai";
const baseUrl = "https://api.okou.ai";
const github = { kind: "builtin", connectorSlug: "github" } as const;
const completion = setupApp({
  context,
  routes: connectorOAuthCompletionRoutes,
  baseUrl,
})(connectorOAuthCompletionContract);
const accounts = setupApp({ context, routes: connectorAccountRoutes })(
  connectorAccountsContract,
);
const builtin = setupApp({ context, routes: builtinConnectorsRoutes, baseUrl })(
  builtinConnectorOauthStartContract,
);
const callbacks = setupApp({
  context,
  routes: builtinConnectorsSlugCallbackRoutes,
  baseUrl,
})(builtinConnectorsSlugCallbackContract);
const automatic = setupApp({
  context,
  routes: builtinConnectorsAutomaticRoutes,
  baseUrl,
})(builtinConnectorAutomaticContract);
const custom = setupApp({
  context,
  routes: customConnectorOAuth2Routes,
  baseUrl,
})(customConnectorOAuth2Contract);

function owner() {
  mockEnv("APP_URL", origin);
  mockEnv("OKOU_API_BACKEND_URL", baseUrl);
  return bdd.user();
}

function freshProof() {
  const proof = randomBytes(32).toString("base64url");
  const proofHash = createHash("sha256").update(proof).digest("hex");
  return { proof, binding: { mode: "native", proofHash } as const };
}

function stateOf(url: string) {
  const state = new URL(url).searchParams.get("state");
  if (!state) {
    throw new Error("Missing authorization state");
  }
  return state;
}

async function stage(
  target: ConnectorOAuthReturnTarget,
  query: Record<string, string>,
) {
  const response = await accept(
    completion.submitReturn({ body: { target, query } }),
    [200],
  );
  expect(response.headers.get("cache-control")).toBe("no-store");
  expect(response.headers.get("referrer-policy")).toBe("no-referrer");
  return response.body;
}

async function finish(
  actor: ApiTestUser | null,
  body: ConnectorOAuthCompletionRequest,
  extraHeaders: Record<string, string> = {},
) {
  return await accept(
    completion.complete({
      headers: bdd.authenticate(actor),
      body,
      extraHeaders,
    }),
    [200, 400, 401, 403],
  );
}

function expectOneCompletion(results: Awaited<ReturnType<typeof finish>>[]) {
  expect(
    results
      .map(({ status }) => {
        return status;
      })
      .sort(),
  ).toStrictEqual([200, 400]);
  const winner = results.find(({ status }) => {
    return status === 200;
  });
  expect(winner?.body).toMatchObject({ status: "success" });
  return winner;
}

async function receipt(
  actor: ApiTestUser,
  attemptId: string,
  target: ConnectorAccountTarget,
) {
  const result = await accept(
    accounts.oauthCompletion({
      headers: bdd.authenticate(actor),
      params: { attemptId },
      query: target,
    }),
    [200, 404],
  );
  return result.status === 200 ? result.body.connectionId : undefined;
}

async function webStart(
  actor: ApiTestUser,
  account: ConnectorAccountMutationIntent = { intent: "add" },
  desktop = false,
) {
  const response = await accept(
    builtin.start({
      headers: bdd.authenticate(actor),
      extraHeaders: {
        origin,
        ...(desktop && { "X-Okou-Connector-Return": "desktop" }),
      },
      params: { connectorSlug: "github" },
      body: { authMethod: "oauth", completion: { mode: "web" }, account },
    }),
    [200],
  );
  const attemptId = response.body.oauthAttemptId;
  const url = new URL(response.body.authorizationUrl);
  expect(url.searchParams.get("code_challenge_method")).toBe("S256");
  const challenge = url.searchParams.get("code_challenge");
  expect(challenge).toMatch(/^[A-Za-z0-9_-]{43}$/u);
  const setCookie = response.headers.get("set-cookie");
  expect(setCookie).toContain(`__Host-okou-oauth-${attemptId}=`);
  expect(setCookie).toMatch(/HttpOnly/u);
  expect(setCookie).toMatch(/Secure/u);
  expect(setCookie).toMatch(/SameSite=Lax/u);
  expect(setCookie).not.toMatch(/Domain=/iu);
  const cookie = setCookie?.split(";")[0];
  if (!cookie) {
    throw new Error("Missing browser proof");
  }
  return {
    attemptId,
    challenge,
    headers: { origin, cookie },
    query: {
      state: stateOf(response.body.authorizationUrl),
      code: randomUUID(),
    },
  };
}

function captureExchanges(challenges: string[] = []) {
  mockGitHubConnectorOAuth();
  const codes: string[] = [];
  server.use(
    http.post(
      "https://github.com/login/oauth/access_token",
      async ({ request }) => {
        const params = new URLSearchParams(await request.text());
        const code = params.get("code");
        const verifier = params.get("code_verifier");
        if (verifier) {
          challenges.push(
            createHash("sha256").update(verifier).digest("base64url"),
          );
        }
        if (code) {
          codes.push(code);
        }
        return HttpResponse.json({
          access_token: `github-access-${code}`,
          scope: "repo,project,workflow",
        });
      },
    ),
  );
  return codes;
}

test("a CLI attempt exposes only a confirmation link and expires without a new deadline", async () => {
  const actor = owner();
  const headers = bdd.authenticate(actor);
  const request = {
    params: { connectorSlug: "github" as const },
    headers,
    body: { account: { intent: "add" as const }, authMethod: "oauth" as const },
  };
  const { body } = await accept(
    builtin.start({ ...request, extraHeaders: { "x-client-type": "CLI" } }),
    [200],
  );
  const id = body.oauthAttemptId;
  expect(body.authorizationUrl).toMatch(
    new RegExp("^" + origin + "/actions/[0-9a-f-]{36}$", "u"),
  );
  expect(body.authorizationUrl).not.toContain(id);
  const read = () => {
    return accept(
      actions.get({
        headers,
        params: { actionId: new URL(body.authorizationUrl).pathname.slice(9) },
      }),
      [200],
    );
  };
  const pending = await read();
  expect(pending.body.request).toStrictEqual({
    actionType: "connector.authorize",
    arguments: { attemptId: id },
  });
  expect(pending.body.dialog.connectorTarget).toStrictEqual(github);
  expect(pending.body.dialog.details[0]).toBe("github");
  expect(pending.body.dialog.actions).toStrictEqual([{ id: "open" }]);
  const preview = await accept(
    accounts.inspect({ headers, body: { selections: [], oauthAttemptId: id } }),
    [200],
  );
  expect(preview.body.pendingAuthorization?.source).toBe("cli");
  await withMockNowForTest(now() + 16 * 60 * 1000, async () => {
    const expired = await read();
    expect(expired.body.status).toBe("expired");
    expect(expired.body.dialog.connectorTarget).toBeUndefined();
    await accept(
      builtin.start({
        ...request,
        extraHeaders: { origin },
        body: {
          ...request.body,
          completion: { mode: "web", confirmationId: id },
        },
      }),
      [400],
    );
  });
});

test("an action releases the delegated OAuth URL once and completes only after the callback", async () => {
  const actor = owner();
  const headers = bdd.authenticate(actor);
  const codes = captureExchanges([]);
  const { body } = await accept(
    builtin.start({
      params: { connectorSlug: "github" },
      headers,
      extraHeaders: { "x-client-type": "CLI" },
      body: { account: { intent: "add" }, authMethod: "oauth" },
    }),
    [200],
  );
  const params = { actionId: new URL(body.authorizationUrl).pathname.slice(9) };
  const open = (user: ApiTestUser, from: string) => {
    return actions.decide({
      params,
      headers: bdd.authenticate(user),
      extraHeaders: { origin: from },
      body: { choice: "open" },
    });
  };
  await accept(open(bdd.user(), origin), [404]);
  await accept(open(actor, "https://other.example.test"), [400]);
  await accept(
    actions.decide({ params, headers, body: { choice: "approve" } }),
    [409],
  );
  const approved = await accept(open(actor, origin), [202]);
  expect(new URL(approved.body.url).hostname).toBe("github.com");
  const cookie = approved.headers.get("set-cookie")?.split(";")[0] ?? "";
  expect(cookie).not.toBe("");
  await accept(open(actor, origin), [404]);
  expect(codes).toStrictEqual([]);
  const { ticket } = await stage(github, {
    state: stateOf(approved.body.url),
    code: randomUUID(),
  });
  const completed = await finish(
    actor,
    { kind: "return", attemptId: body.oauthAttemptId, ticket },
    { origin, cookie },
  );
  expect(completed.body).toMatchObject({ status: "success" });
  const after = await accept(open(actor, origin), [200]);
  expect(after.body.status).toBe("completed");
  expect(codes).toHaveLength(1);
});

async function openDelegatedAction(actor: ApiTestUser, link: string) {
  const opened = await accept(
    actions.decide({
      params: { actionId: new URL(link).pathname.slice(9) },
      headers: bdd.authenticate(actor),
      extraHeaders: { origin },
      body: { choice: "open" },
    }),
    [202],
  );
  expect(opened.headers.get("set-cookie")).toBeTruthy();
  return new URL(opened.body.url);
}

test("the action selects the stored OpenID provider without a method from the browser", async () => {
  const actor = owner();
  const openid = setupApp({
    context,
    routes: builtinConnectorsRoutes,
    baseUrl,
  })(builtinConnectorOpenIdStartContract);
  const { body } = await accept(
    openid.start({
      headers: bdd.authenticate(actor),
      params: { connectorSlug: "steam" },
      extraHeaders: { "x-client-type": "CLI" },
      body: { account: { intent: "add" }, authMethod: "openid" },
    }),
    [200],
  );
  const provider = await openDelegatedAction(actor, body.authorizationUrl);
  expect(provider.origin + provider.pathname).toBe(
    "https://steamcommunity.com/openid/login",
  );
  expect(provider.searchParams.get("openid.mode")).toBe("checkid_setup");
});

test("the action continues the built-in automatic MCP attempt", async () => {
  const actor = owner();
  const fixture = automaticMcpCatalogFixture("oauth");
  const provider = mockAutomaticMcpOAuthProvider(context, {
    registration: "cimd",
    endpoint: fixture.endpoint,
  });
  const { body } = await accept(
    automatic.start({
      headers: bdd.authenticate(actor),
      params: { connectorSlug: fixture.slug },
      extraHeaders: { "x-client-type": "CLI" },
      body: { account: { intent: "add" }, authMethod: fixture.methodId },
    }),
    [200],
  );
  if (body.result !== "authorization") {
    throw new Error("Expected delegated MCP authorization");
  }
  const destination = await openDelegatedAction(actor, body.authorizationUrl);
  expect(destination.origin + destination.pathname).toBe(
    provider.issuer + "/authorize",
  );
  expect(provider.tokenBodies).toHaveLength(0);
});

test("the action releases a custom MCP provider URL without exchanging a token", async () => {
  const actor = owner();
  const { id, issuer, exchanges } = await customFixture(
    actor,
    "custom-automatic",
  );
  const { body } = await accept(
    custom.start({
      headers: bdd.authenticate(actor),
      params: { id },
      extraHeaders: { "x-client-type": "CLI" },
      body: { account: { intent: "add" } },
    }),
    [200],
  );
  if (body.result !== "authorization") {
    throw new Error("Expected delegated MCP authorization");
  }
  const destination = await openDelegatedAction(actor, body.authorizationUrl);
  expect(destination.origin + destination.pathname).toBe(issuer + "/authorize");
  expect(exchanges).toHaveLength(0);
});

test("automatic confirmation only identifies an account when reconnecting", async () => {
  const actor = owner();
  const headers = bdd.authenticate(actor);
  const fixture = automaticMcpCatalogFixture("oauth");
  const provider = mockAutomaticMcpOAuthProvider(context, {
    registration: "cimd",
    endpoint: fixture.endpoint,
  });
  const params = { connectorSlug: fixture.slug };
  const confirm = async (account: ConnectorAccountMutationIntent) => {
    const body = { authMethod: fixture.methodId, account };
    const { body: pending } = await accept(
      automatic.start({
        headers,
        params,
        body,
        extraHeaders: { "x-client-type": "CLI" },
      }),
      [200],
    );
    if (pending.result !== "authorization") {
      throw new Error("Expected a confirmation link");
    }
    const id = pending.oauthAttemptId;
    expect(pending.authorizationUrl).toMatch(
      new RegExp("^" + origin + "/actions/[0-9a-f-]{36}$", "u"),
    );
    expect(pending.authorizationUrl).not.toContain(id);
    const approved = await accept(
      automatic.start({
        headers,
        params,
        body: { ...body, completion: { mode: "web", confirmationId: id } },
        extraHeaders: { origin },
      }),
      [200],
    );
    if (approved.body.result !== "authorization") {
      throw new Error("Expected browser authorization");
    }
    expect(approved.body.oauthAttemptId).toBe(id);
    expect(approved.body.connectionId).toBe(pending.connectionId);
    return {
      ...approved.body,
      cookie: approved.headers.get("set-cookie")?.split(";")[0] ?? "",
    };
  };

  const added = await confirm({ intent: "add" });
  expect(added.connectionId).toBeUndefined();
  const staged = await stage(
    { kind: "automatic" },
    {
      state: stateOf(added.authorizationUrl),
      code: randomUUID(),
      iss: provider.issuer,
    },
  );
  const completed = await finish(
    actor,
    { kind: "return", ...staged },
    { origin, cookie: added.cookie },
  );
  expect(completed.body).toMatchObject({ status: "success" });
  const connectionId = await receipt(
    actor,
    added.oauthAttemptId,
    fixture.target,
  );
  if (!connectionId) {
    throw new Error("Missing automatic account receipt");
  }
  const reconnect = await confirm({ intent: "reconnect", connectionId });
  expect(reconnect.connectionId).toBe(connectionId);
});

test.each(["custom", "custom-automatic"] as const)(
  "%s keeps the reserved account ID through browser confirmation and completion",
  async (family) => {
    const actor = owner();
    const headers = bdd.authenticate(actor);
    const { id, issuer } = await customFixture(actor, family);
    const params = { id };
    const account = { intent: "add" } as const;
    const { body: pending } = await accept(
      custom.start({
        params,
        headers,
        extraHeaders: { "x-client-type": "CLI" },
        body: { account },
      }),
      [200],
    );
    if (pending.result !== "authorization") {
      throw new Error("Expected a confirmation link");
    }
    const attemptId = pending.oauthAttemptId;
    expect(pending.connectionId).toBe(attemptId);
    const approved = await accept(
      custom.start({
        params,
        headers,
        extraHeaders: { origin },
        body: {
          account,
          completion: { mode: "web", confirmationId: attemptId },
        },
      }),
      [200],
    );
    if (approved.body.result !== "authorization") {
      throw new Error("Expected browser authorization");
    }
    expect(approved.body.connectionId).toBe(pending.connectionId);
    const { ticket } = await stage(
      { kind: "custom" },
      {
        state: stateOf(approved.body.authorizationUrl),
        code: randomUUID(),
        ...(issuer ? { iss: issuer } : {}),
      },
    );
    const cookie = approved.headers.get("set-cookie")?.split(";")[0] ?? "";
    const completed = await finish(
      actor,
      { kind: "return", attemptId, ticket },
      { origin, cookie },
    );
    expect(completed.body).toMatchObject({ status: "success" });
    await expect(
      receipt(actor, attemptId, { kind: "custom", customConnectorId: id }),
    ).resolves.toBe(pending.connectionId);
  },
);

test.each<Record<string, string>>([
  {},
  { "x-client-type": "App", "x-client-version": "invalid" },
  { "x-client-type": "Android", "x-client-version": "invalid" },
])(
  "requires a binding regardless of client version %j",
  async (extraHeaders) => {
    const actor = owner();
    await accept(
      builtin.start({
        headers: bdd.authenticate(actor),
        extraHeaders,
        params: { connectorSlug: "github" },
        body: { authMethod: "oauth", account: { intent: "add" } },
      }),
      [400],
    );
    mockGitHubConnectorOAuth();
    const attempt = await webStart(actor);
    const staged = await stage(github, attempt.query);
    const body = {
      kind: "return" as const,
      attemptId: staged.attemptId,
      ticket: staged.ticket,
    };
    expect(
      (await finish(actor, body, { origin, ...extraHeaders })).status,
    ).toBe(400);
    const headers = { ...attempt.headers, ...extraHeaders };
    expect((await finish(null, body, headers)).status).toBe(401);
    expect((await finish(actor, body, headers)).body).toMatchObject({
      status: "success",
    });
  },
);

test("pinned iOS uses browser Strava parameters for ten minutes while native clients retain the app flow", async () => {
  const actor = owner();
  const headers = bdd.authenticate(actor);
  mockOptionalEnv("STRAVA_OAUTH_CLIENT_ID", "test-client");
  mockOptionalEnv("STRAVA_OAUTH_CLIENT_SECRET", "test-secret");
  const params = { connectorSlug: "strava" } as const;
  const account = { intent: "add" } as const;
  const body = {
    account,
    authMethod: "oauth",
    callbackTarget: "app",
    nativeCallback: "ios-https",
    nativeAppAuthorization: "ios",
  } as const;
  const extraHeaders = {
    "x-client-type": "iOS",
    "x-client-version": "0.105.0",
    "x-client-distribution": "app-store",
  };
  const start = async () => {
    const response = await accept(
      builtin.start({ headers, extraHeaders, params, body }),
      [200],
    );
    expect(response.body.nativeAppAuthorization).toBeUndefined();
    const id = response.body.oauthAttemptId;
    expect(response.body.nativeCallbackUrl).toContain(id);
    expect(response.body.authorizationUrl).toMatch(
      new RegExp("^" + origin + "/actions/[0-9a-f-]{36}$", "u"),
    );
    expect(response.body.authorizationUrl).not.toContain(id);
    return id;
  };
  const id = await start();
  const unused = await start();
  const confirmed = await accept(
    builtin.start({
      headers,
      extraHeaders: { origin },
      params,
      body: {
        account,
        authMethod: "oauth",
        completion: { mode: "web", confirmationId: id },
      },
    }),
    [200],
  );
  const provider = new URL(confirmed.body.authorizationUrl);
  expect(provider.pathname).toBe("/oauth/authorize");
  expect(provider.searchParams.get("redirect_uri")).toBe(
    `${origin}/connectors/strava/callback`,
  );
  expect(confirmed.body.oauthAttemptId).toBe(id);
  const current = await accept(
    builtin.start({
      headers,
      extraHeaders: { "x-client-type": "iOS" },
      params,
      body: { ...body, completion: freshProof().binding },
    }),
    [200],
  );
  expect(current.body.nativeAppAuthorization?.provider).toBe("strava");
  expect(new URL(current.body.authorizationUrl).pathname).toBe(
    "/oauth/mobile/authorize",
  );
  await withMockNowForTest(now() + 11 * 60 * 1000, async () => {
    const preview = await accept(
      accounts.inspect({
        headers,
        body: { selections: [], oauthAttemptId: unused },
      }),
      [200],
    );
    expect(preview.body.pendingAuthorization).toBeUndefined();
    await accept(
      completion.submitReturn({
        body: {
          target: { kind: "builtin", connectorSlug: "strava" },
          query: {
            state: stateOf(confirmed.body.authorizationUrl),
            error: "access_denied",
          },
        },
      }),
      [400],
    );
  });
});

test.each(["success", "error"] as const)(
  "approves the browser only once and returns %s to the original iOS attempt",
  async (status) => {
    const actor = owner();
    const other = bdd.user();
    const codes = captureExchanges([]);
    const headers = bdd.authenticate(actor);
    const params = { connectorSlug: "github" } as const;
    const account = { intent: "add" } as const;
    const started = await accept(
      builtin.start({
        headers,
        extraHeaders: {
          "x-client-type": "iOS",
          "x-client-version": "0.105.0",
          "x-client-distribution": "app-store",
        },
        params,
        body: {
          account,
          authMethod: "oauth",
          nativeCallback: "ios-https",
          nativeAppAuthorization: "ios",
        },
      }),
      [200],
    );
    const { oauthAttemptId: id, authorizationUrl } = started.body;
    expect(started.body.connectionId).toBe(id);
    expect(authorizationUrl).toMatch(
      new RegExp("^" + origin + "/actions/[0-9a-f-]{36}$", "u"),
    );
    expect(authorizationUrl).not.toContain(id);
    expect(started.body.nativeAppAuthorization).toBeUndefined();
    expect(started.body.nativeCallbackUrl).toContain(id);
    const action = (user: ApiTestUser) => {
      return actions.get({
        headers: bdd.authenticate(user),
        params: { actionId: new URL(authorizationUrl).pathname.slice(9) },
      });
    };
    await accept(action(other), [404]);
    const before = await accept(action(actor), [200]);
    expect(before.body.status).toBe("pending");
    expect(before.body.dialog.connectorTarget).toStrictEqual(github);
    const inspect = (user: ApiTestUser) => {
      return accept(
        accounts.inspect({
          headers: bdd.authenticate(user),
          body: { selections: [], oauthAttemptId: id },
        }),
        [200],
      );
    };
    expect((await inspect(other)).body.pendingAuthorization).toBeUndefined();
    expect((await inspect(actor)).body.pendingAuthorization).toMatchObject({
      target: github,
      account,
      source: "ios",
      authMethod: "oauth",
    });
    const approve = (user: ApiTestUser) => {
      return accept(
        builtin.start({
          headers: bdd.authenticate(user),
          extraHeaders: { origin },
          params,
          body: {
            account,
            authMethod: "oauth",
            completion: { mode: "web", confirmationId: id },
          },
        }),
        [200, 400],
      );
    };
    expect((await approve(other)).status).toBe(400);
    await expect(receipt(actor, id, github)).resolves.toBeUndefined();
    const results = await Promise.all([approve(actor), approve(actor)]);
    expect(
      results
        .map((result) => {
          return result.status;
        })
        .sort(),
    ).toStrictEqual([200, 400]);
    const approved = results.find((result) => {
      return result.status === 200;
    });
    if (!approved || approved.status !== 200) {
      throw new Error("Missing browser authorization");
    }
    expect(approved.body.oauthAttemptId).toBe(id);
    expect(approved.body.connectionId).toBe(id);
    expect(codes).toHaveLength(0);
    const result = await stage(github, {
      ...(status === "success"
        ? { code: randomUUID() }
        : { error: "access_denied" }),
      state: stateOf(approved.body.authorizationUrl),
    });
    expect(result.nativeAppReturn).toBeUndefined();
    const cookie = approved.headers.get("set-cookie")?.split(";")[0] ?? "";
    const completed = await finish(
      actor,
      { kind: "return", ...result },
      { origin, cookie },
    );
    expect(completed.body).toMatchObject({
      status,
      nativeAppReturn: { platform: "ios", attemptId: id },
    });
    const connected = status === "success";
    await expect(receipt(actor, id, github)).resolves.toBe(
      connected ? id : undefined,
    );
    if (connected) {
      const after = await accept(action(actor), [200]);
      expect(after.body.status).toBe("completed");
    } else {
      await accept(action(actor), [404]);
    }
    expect(codes).toHaveLength(connected ? 1 : 0);
  },
);

describe("Bound connector OAuth completion", () => {
  it("does not issue a Web proof to another origin or permit mismatched native platforms", async () => {
    const actor = owner();
    mockGitHubConnectorOAuth();
    const headers = bdd.authenticate(actor);
    const params = { connectorSlug: "github" };
    const account = { intent: "add" } as const;
    const result = await accept(
      builtin.start({
        headers,
        params,
        extraHeaders: { origin: "https://other.example" },
        body: { authMethod: "oauth", completion: { mode: "web" }, account },
      }),
      [400],
    );
    expect(result.headers.get("set-cookie")).toBeNull();
    await accept(
      builtin.start({
        headers,
        params,
        body: {
          authMethod: "oauth",
          nativeAppAuthorization: "ios",
          nativeCallback: "android-https",
          completion: freshProof().binding,
          account,
        },
      }),
      [400],
    );
  });
  it("returns Desktop tickets through both callback routes and redeems only with the initiating cookie", async () => {
    const actor = owner();
    const codes = captureExchanges();
    const { attemptId, query, headers } = await webStart(
      actor,
      { intent: "add" },
      true,
    );
    const staged = await stage(github, query);
    expect(staged).toMatchObject({ attemptId, desktopReturn: true });
    const redirect = await accept(
      callbacks.callback({ params: { connectorSlug: "github" }, query }),
      [307],
    );
    const href = new URL(redirect.headers.get("location") ?? "");
    expect(href.origin + href.pathname).toBe(
      origin + "/connectors/oauth/return",
    );
    expect(href.search).toBe("");
    const fragment = new URLSearchParams(href.hash.slice(1));
    expect(Object.fromEntries(fragment)).toStrictEqual({
      platform: "desktop",
      attemptId,
      ticket: expect.stringMatching(/^[A-Za-z0-9_-]{43}$/u),
    });
    const body = { kind: "return", attemptId, ticket: staged.ticket } as const;
    expect((await finish(actor, body, { origin })).status).toBe(400);
    expect(codes).toStrictEqual([]);
    expect((await finish(actor, body, headers)).body).toMatchObject({
      status: "success",
    });
    await expect(receipt(actor, attemptId, github)).resolves.toBeDefined();
    expect((await finish(actor, body, headers)).status).toBe(400);
    expect(codes).toStrictEqual([query.code]);
  });

  it("requires the initiating browser, user and workspace, then exchanges only the selected return once", async () => {
    const actor = owner();
    const challenges: string[] = [];
    const codes = captureExchanges(challenges);
    const { attemptId, query, headers, challenge } = await webStart(actor);
    const legacy = await accept(
      callbacks.callback({
        params: { connectorSlug: "github" },
        query: { ...query, responseMode: "json" },
      }),
      [200],
    );
    expect(legacy.body).toMatchObject({ status: "error" });
    const redirect = await accept(
      callbacks.callback({ params: { connectorSlug: "github" }, query }),
      [307],
    );
    const location = new URL(redirect.headers.get("location") ?? "");
    expect(location.origin + location.pathname).toBe(
      origin + "/connectors/oauth/return",
    );
    expect(location.search).toBe("");
    expect(location.href).not.toContain(query.code);
    expect(location.href).not.toContain(query.state);
    expect(redirect.headers.get("referrer-policy")).toBe("no-referrer");
    const ticket = new URLSearchParams(location.hash.slice(1)).get("ticket");
    if (!ticket) {
      throw new Error("Missing browser ticket");
    }
    const body = { kind: "return", attemptId, ticket } as const;
    const sibling = await stage(github, { ...query, code: "other-result" });
    expect(sibling.ticket).not.toBe(ticket);
    expect((await finish(null, body, headers)).status).toBe(401);
    expect(
      (
        await finish(
          bdd.user({ userId: actor.userId, orgId: null }),
          body,
          headers,
        )
      ).status,
    ).toBe(401);
    expect(
      (await finish(bdd.user({ orgId: actor.orgId }), body, headers)).status,
    ).toBe(400);
    expect(
      (await finish(bdd.user({ userId: actor.userId }), body, headers)).status,
    ).toBe(400);
    expect((await finish(actor, body, { origin })).status).toBe(400);
    expect(
      (
        await finish(actor, body, {
          ...headers,
          origin: "https://other.example",
        })
      ).status,
    ).toBe(400);
    expect(
      (await finish(actor, { ...body, ticket: freshProof().proof }, headers))
        .status,
    ).toBe(400);
    const other = await webStart(actor);
    expect((await finish(actor, body, other.headers)).status).toBe(400);
    await expect(receipt(actor, attemptId, github)).resolves.toBeUndefined();
    expect(codes).toStrictEqual([]);
    const results = await Promise.all([
      finish(actor, body, headers),
      finish(actor, body, headers),
    ]);
    const winner = expectOneCompletion(results);
    expect(winner?.headers.get("set-cookie")).toContain(
      `__Host-okou-oauth-${attemptId}=; Max-Age=0`,
    );
    expect(codes).toStrictEqual([query.code]);
    expect(challenges).toStrictEqual([challenge]);
    await expect(receipt(actor, attemptId, github)).resolves.toBeDefined();
    expect(
      (await finish(actor, { ...body, ticket: sibling.ticket }, headers))
        .status,
    ).toBe(400);
    await expect(
      receipt(actor, other.attemptId, github),
    ).resolves.toBeUndefined();
  });

  it.each([
    {
      failure: "a code rejection in HTTP 200",
      response: HttpResponse.json({
        error: "bad_verification_code",
        error_description: "private provider detail",
      }),
    },
    {
      failure: "an HTTP 522 timeout",
      response: HttpResponse.html("<p>private provider detail</p>", {
        status: 522,
      }),
    },
  ])(
    "requires a fresh GitHub authorization after $failure",
    async ({ response }) => {
      const actor = owner();
      const subsequentCodes = captureExchanges();
      server.use(
        http.post(
          "https://github.com/login/oauth/access_token",
          () => {
            return response;
          },
          { once: true },
        ),
      );
      async function start() {
        const { attemptId, query, headers } = await webStart(actor);
        const { ticket } = await stage(github, query);
        return {
          body: { kind: "return", attemptId, ticket } as const,
          headers,
          code: query.code,
        };
      }

      const first = await start();
      const rejected = await finish(actor, first.body, first.headers);
      expect(rejected.status).toBe(200);
      expect(rejected.body).toMatchObject({
        status: "error",
        message: "OAuth authorization failed. Please try again.",
      });
      await expect(
        receipt(actor, first.body.attemptId, github),
      ).resolves.toBeUndefined();
      const listed = await accept(
        accounts.connections({
          headers: bdd.authenticate(actor),
          query: github,
        }),
        [200],
      );
      expect(listed.body.connections).toStrictEqual([]);
      expect((await finish(actor, first.body, first.headers)).status).toBe(400);
      expect(subsequentCodes).toStrictEqual([]);

      const fresh = await start();
      const completed = await finish(actor, fresh.body, fresh.headers);
      expect(completed.body).toMatchObject({ status: "success" });
      expect(subsequentCodes).toStrictEqual([fresh.code]);
      await expect(
        receipt(actor, fresh.body.attemptId, github),
      ).resolves.toBeDefined();
    },
  );

  it("binds the target and caps returns without replacing an earlier ticket", async () => {
    const actor = owner();
    const codes = captureExchanges();
    const { attemptId, query, headers } = await webStart(actor);
    await accept(
      completion.submitReturn({
        body: {
          target: github,
          query: {
            ...query,
            scope: "s".repeat(8100),
            domain: "d".repeat(8100),
            realmId: "r".repeat(8100),
            extra: "z".repeat(3000),
          },
        },
      }),
      [400],
    );
    for (const target of [
      { kind: "builtin", connectorSlug: "notion" },
      { kind: "automatic" },
      { kind: "custom" },
    ] as const) {
      await accept(completion.submitReturn({ body: { target, query } }), [400]);
    }
    await accept(
      completion.submitReturn({
        body: { target: github, query: { ...query, error: "access_denied" } },
      }),
      [400],
    );
    const denial = await stage(github, {
      state: query.state,
      error: "access_denied",
      error_description: "private text",
    });
    const pending = await Promise.all(
      Array.from({ length: 8 }, async () => {
        return await accept(
          completion.submitReturn({ body: { target: github, query } }),
          [200, 400],
        );
      }),
    );
    expect(
      pending.filter((result) => {
        return result.status === 200;
      }),
    ).toHaveLength(7);
    const body = { kind: "return", attemptId, ticket: denial.ticket } as const;
    expect((await finish(actor, body)).status).toBe(400);
    const cancelled = await finish(actor, body, headers);
    expect(cancelled.body).toStrictEqual({
      status: "error",
      message: "Connector authorization cancelled",
    });
    expect((await finish(actor, body, headers)).status).toBe(400);
    await expect(receipt(actor, attemptId, github)).resolves.toBeUndefined();
    expect(codes).toStrictEqual([]);
  });

  describe.each([
    {
      connectorSlug: "quickbooks",
      tokenUrl: "https://oauth.platform.intuit.com/oauth2/v1/tokens/bearer",
      field: "realmId",
      value: "12345",
    },
    {
      connectorSlug: "datadog",
      tokenUrl: "https://api.us3.datadoghq.com/oauth2/v1/token",
      field: "domain",
      value: "us3.datadoghq.com",
    },
    {
      connectorSlug: "strava",
      tokenUrl: "https://www.strava.com/oauth/token",
      field: "scope",
      value: "read,activity:read_all,profile:read_all",
    },
  ])(
    "$connectorSlug callback with $field",
    ({ connectorSlug, tokenUrl, field, value }) => {
      async function startAttempt() {
        const actor = owner();
        const { binding, proof } = freshProof();
        const target = { kind: "builtin", connectorSlug } as const;
        const prefix = connectorSlug.toUpperCase();
        mockOptionalEnv(`${prefix}_OAUTH_CLIENT_ID`, "test-client");
        mockOptionalEnv(`${prefix}_OAUTH_CLIENT_SECRET`, "test-secret");
        const exchanges: (string | null)[] = [];
        server.use(
          http.post(tokenUrl, async ({ request }) => {
            exchanges.push(
              new URLSearchParams(await request.text()).get("code"),
            );
            return HttpResponse.json({
              access_token: "test-access",
              refresh_token: "test-refresh",
              expires_in: 3600,
              scope: connectorSlug === "strava" ? value : undefined,
            });
          }),
          http.get(
            "https://accounts.platform.intuit.com/v1/openid_connect/userinfo",
            () => {
              return HttpResponse.json({ sub: "quickbooks-user" });
            },
          ),
          http.get("https://www.strava.com/api/v3/athlete", () => {
            return HttpResponse.json({ id: 42, firstname: "Ada" });
          }),
        );
        const started = await accept(
          builtin.start({
            headers: bdd.authenticate(actor),
            params: { connectorSlug },
            body: {
              account: { intent: "add" },
              authMethod: "oauth",
              nativeCallback: "android-https",
              nativeAppAuthorization: "android",
              completion: binding,
            },
          }),
          [200],
        );
        const attemptId = started.body.oauthAttemptId;
        const query = {
          state: stateOf(started.body.authorizationUrl),
          code: randomUUID(),
        };
        const body = { kind: "return", attemptId, proof } as const;
        return { actor, target, body, query, exchanges };
      }

      it("preserves the attempt after invalid input and exchanges only once on concurrent retry", async () => {
        const { actor, target, body, query, exchanges } = await startAttempt();
        const invalid = await stage(
          target,
          field === "domain" ? { ...query, domain: "other.example" } : query,
        );
        expect(
          (await finish(actor, { ...body, ticket: invalid.ticket })).status,
        ).toBe(400);
        expect(exchanges).toHaveLength(0);
        await expect(
          receipt(actor, body.attemptId, target),
        ).resolves.toBeUndefined();

        const { ticket } = await stage(target, { ...query, [field]: value });
        const results = await Promise.all([
          finish(actor, { ...body, ticket }),
          finish(actor, { ...body, ticket }),
        ]);
        expectOneCompletion(results);
        expect(exchanges).toStrictEqual([query.code]);
        await expect(
          receipt(actor, body.attemptId, target),
        ).resolves.toBeDefined();
      });

      it("cancels without success fields and retires the pending code", async () => {
        const { actor, target, body, query, exchanges } = await startAttempt();
        const valid = await stage(target, { ...query, [field]: value });
        const denied = await stage(target, {
          state: query.state,
          error: "access_denied",
        });
        const cancelled = await finish(actor, {
          ...body,
          ticket: denied.ticket,
        });
        expect(cancelled.body).toStrictEqual({
          status: "error",
          message: "Connector authorization cancelled",
        });
        expect(
          (await finish(actor, { ...body, ticket: valid.ticket })).status,
        ).toBe(400);
        expect(exchanges).toHaveLength(0);
        await expect(
          receipt(actor, body.attemptId, target),
        ).resolves.toBeUndefined();
      });
    },
  );

  it("keeps account addition and targeted reconnect separate", async () => {
    const actor = owner();
    async function connect(
      userId: number,
      account?: ConnectorAccountMutationIntent,
    ) {
      mockGitHubConnectorOAuth({ userId, login: `user-${userId}` });
      const { attemptId, query, headers } = await webStart(actor, account);
      const { ticket } = await stage(github, query);
      const result = await finish(
        actor,
        { kind: "return", attemptId, ticket },
        headers,
      );
      expect(result.body).toMatchObject({ status: "success" });
      const id = await receipt(actor, attemptId, github);
      if (!id) {
        throw new Error("Missing completion receipt");
      }
      return id;
    }
    const first = await connect(45);
    const second = await connect(46);
    expect(second).not.toBe(first);
    await expect(
      connect(45, { intent: "reconnect", connectionId: first }),
    ).resolves.toBe(first);
  });
});

const families = [
  "builtin",
  "automatic",
  "custom",
  "custom-automatic",
] as const;
type Family = (typeof families)[number];

interface NativeAttempt {
  readonly actor: ApiTestUser;
  readonly proof: string;
  readonly attemptId: string;
  readonly state: string;
  readonly issuer?: string;
  readonly target: ConnectorOAuthReturnTarget;
  readonly account: ConnectorAccountTarget;
  readonly exchanges: readonly unknown[];
}

async function nativeStart(family: Family): Promise<NativeAttempt> {
  const actor = owner();
  const { binding, proof } = freshProof();
  const account = { intent: "add" } as const;
  const headers = bdd.authenticate(actor);
  const nativeCallback = "android-https";
  if (family === "builtin") {
    const exchanges = captureExchanges();
    const started = await accept(
      builtin.start({
        headers,
        params: { connectorSlug: "github" },
        body: {
          authMethod: "oauth",
          completion: binding,
          nativeCallback,
          account,
        },
      }),
      [200],
    );
    return {
      actor,
      proof,
      attemptId: started.body.oauthAttemptId,
      state: stateOf(started.body.authorizationUrl),
      target: github,
      account: github,
      exchanges,
    };
  }
  if (family === "automatic") {
    const fixture = automaticMcpCatalogFixture("oauth");
    const provider = mockAutomaticMcpOAuthProvider(context, {
      registration: "cimd",
      endpoint: fixture.endpoint,
    });
    const started = await accept(
      automatic.start({
        headers,
        params: { connectorSlug: fixture.slug },
        body: {
          authMethod: fixture.methodId,
          completion: binding,
          nativeCallback,
          account,
        },
      }),
      [200],
    );
    if (started.body.result !== "authorization") {
      throw new Error("Expected OAuth");
    }
    return {
      actor,
      proof,
      attemptId: started.body.oauthAttemptId,
      state: stateOf(started.body.authorizationUrl),
      target: { kind: "automatic" },
      account: fixture.target,
      issuer: provider.issuer,
      exchanges: provider.tokenBodies,
    };
  }
  const fixture = await customFixture(actor, family);
  const started = await accept(
    custom.start({
      params: { id: fixture.id },
      headers: {
        ...headers,
        "x-okou-native-connector-callback": nativeCallback,
      },
      body: { account, completion: binding },
    }),
    [200],
  );
  if (started.body.result !== "authorization") {
    throw new Error("Expected custom OAuth");
  }
  const url = new URL(started.body.authorizationUrl);
  expect(url.searchParams.get("code_challenge_method")).toBe("S256");
  return {
    actor,
    proof,
    attemptId: started.body.oauthAttemptId,
    state: stateOf(url.href),
    target: { kind: "custom" },
    account: { kind: "custom", customConnectorId: fixture.id },
    issuer: fixture.issuer,
    exchanges: fixture.exchanges,
  };
}

async function customFixture(
  actor: ApiTestUser,
  family: "custom" | "custom-automatic",
) {
  if (family === "custom-automatic") {
    const provider = mockAutomaticMcpOAuthProvider(context, {
      registration: "dcr",
      authentication: "oauth",
      endpoint: `https://automatic-${randomUUID()}.example.test/server`,
    });
    const connector = await connectors.createCustomConnector(actor, {
      kind: "mcp",
      displayName: "Automatic",
      endpoint: provider.endpoint,
      transport: "streamable-http",
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });
    return {
      id: connector.id,
      issuer: provider.issuer,
      exchanges: provider.tokenBodies,
    };
  }
  const provider = mockCustomConnectorOAuth2Provider(context, {
    initialScope: "read",
  });
  const connector = await connectors.createCustomConnector(actor, {
    displayName: "Static OAuth",
    prefixTemplates: [`https://static-${randomUUID()}.example.test/`],
    fields: [],
    headerInjections: [
      { name: "Authorization", valueTemplate: "Bearer {{oauth.access_token}}" },
    ],
    queryInjections: [],
    authMode: "oauth",
    oauthConfig: {
      providerAdapter: "standard",
      clientId: "static-client",
      clientSecret: "test-client-secret",
      authorizationUrl: provider.authorizationUrl,
      tokenUrl: provider.tokenUrl,
      tokenEndpointAuthMethod: "client_secret_post",
      pkceMethod: "S256",
      scopes: ["read"],
      authorizationParams: {},
    },
  });
  return {
    id: connector.id,
    issuer: undefined,
    exchanges: provider.tokenBodies,
  };
}

async function legacyJson(
  attempt: NativeAttempt,
  query: Record<string, string>,
) {
  const data = { ...query, responseMode: "json" as const };
  switch (attempt.target.kind) {
    case "builtin": {
      return (
        await accept(
          callbacks.callback({
            params: { connectorSlug: attempt.target.connectorSlug },
            query: data,
          }),
          [200],
        )
      ).body;
    }
    case "automatic": {
      return (await accept(automatic.callback({ query: data }), [200])).body;
    }
    case "custom": {
      return (await accept(custom.callback({ query: data }), [200])).body;
    }
  }
}

test.each(["android", "ios"] as const)(
  "keeps the %s ticket in the verified return fragment and waits for the app",
  async (platform) => {
    const actor = owner();
    const { binding } = freshProof();
    const params = { connectorSlug: "github" as const };
    const started = await accept(
      builtin.start({
        headers: bdd.authenticate(actor),
        params,
        body: {
          authMethod: "oauth",
          account: { intent: "add" },
          completion: binding,
          nativeCallback: platform === "ios" ? "ios-https" : "android-https",
        },
      }),
      [200],
    );
    const id = started.body.oauthAttemptId;
    const redirect = await accept(
      callbacks.callback({
        params,
        query: {
          state: stateOf(started.body.authorizationUrl),
          code: randomUUID(),
        },
      }),
      [307],
    );
    const location = new URL(redirect.headers.get("location") ?? "");
    expect(location.origin + location.pathname).toBe(
      origin + "/native/connector-authorization",
    );
    expect(location.searchParams.get("attemptId")).toBe(id);
    expect(location.searchParams.get("platform") ?? "ios").toBe(platform);
    expect(location.searchParams.has("ticket")).toBeFalsy();
    expect(location.hash).toMatch(/^#ticket=[A-Za-z0-9_-]{43}$/u);
    await expect(receipt(actor, id, github)).resolves.toBeUndefined();
  },
);

describe.each(families)("Bound %s HTTPS return", (family) => {
  it("can recover after mismatches and gives only one concurrent completion a receipt", async () => {
    const attempt = await nativeStart(family);
    const {
      actor,
      proof,
      attemptId,
      state,
      issuer,
      target,
      account,
      exchanges,
    } = attempt;
    const query = {
      state,
      code: randomUUID(),
      ...(issuer ? { iss: issuer } : {}),
    };
    await expect(legacyJson(attempt, query)).resolves.toMatchObject({
      status: "error",
    });
    const staged = await stage(target, query);
    expect(staged.nativeAppReturn).toMatchObject({
      attemptId,
      platform: "android",
    });
    const body = {
      kind: "return",
      proof,
      attemptId,
      ticket: staged.ticket,
    } as const;
    expect(
      (await finish(actor, { kind: "sdk", proof, attemptId, query })).status,
    ).toBe(400);
    expect(
      (await finish(actor, { ...body, proof: freshProof().proof })).status,
    ).toBe(400);
    expect((await finish(bdd.user({ orgId: actor.orgId }), body)).status).toBe(
      400,
    );
    if (issuer) {
      const wrong = await stage(target, {
        ...query,
        iss: "https://other.example",
      });
      expect(
        (await finish(actor, { ...body, ticket: wrong.ticket })).status,
      ).toBe(400);
    }
    await expect(receipt(actor, attemptId, account)).resolves.toBeUndefined();
    expect(exchanges).toHaveLength(0);
    const duplicate = await stage(target, query);
    const results = await Promise.all([
      finish(actor, body),
      finish(actor, { ...body, ticket: duplicate.ticket }),
    ]);
    expectOneCompletion(results);
    expect(exchanges).toHaveLength(1);
    await expect(receipt(actor, attemptId, account)).resolves.toBeDefined();
    expect((await finish(actor, body)).status).toBe(400);
  });

  it("requires proof for denial and invalidates the pending grant on cancellation", async () => {
    const {
      actor,
      proof,
      attemptId,
      state,
      issuer,
      target,
      account,
      exchanges,
    } = await nativeStart(family);
    const fields = { state, ...(issuer ? { iss: issuer } : {}) };
    const grant = await stage(target, { ...fields, code: randomUUID() });
    const denied = await stage(target, { ...fields, error: "access_denied" });
    const body = { kind: "return", attemptId, ticket: denied.ticket } as const;
    expect((await finish(actor, body)).status).toBe(400);
    if (issuer) {
      const mismatch = await stage(target, {
        state,
        iss: "https://other.example",
        error: "access_denied",
      });
      expect(
        (await finish(actor, { ...body, proof, ticket: mismatch.ticket }))
          .status,
      ).toBe(400);
    }
    expect((await finish(actor, { ...body, proof })).body).toMatchObject({
      status: "error",
    });
    expect(
      (await finish(actor, { ...body, proof, ticket: grant.ticket })).status,
    ).toBe(400);
    expect(exchanges).toHaveLength(0);
    await expect(receipt(actor, attemptId, account)).resolves.toBeUndefined();
  });

  it("expires every return with its parent attempt", async () => {
    const {
      actor,
      proof,
      attemptId,
      state,
      issuer,
      target,
      account,
      exchanges,
    } = await nativeStart(family);
    const query = {
      state,
      code: randomUUID(),
      ...(issuer ? { iss: issuer } : {}),
    };
    const { ticket } = await stage(target, query);
    await withMockNowForTest(now() + 16 * 60 * 1000, async () => {
      expect(
        (await finish(actor, { kind: "return", proof, attemptId, ticket }))
          .status,
      ).toBe(400);
      await accept(completion.submitReturn({ body: { target, query } }), [400]);
      await expect(receipt(actor, attemptId, account)).resolves.toBeUndefined();
      expect(exchanges).toHaveLength(0);
    });
  });
});
