import {
  startOAuth,
  completeOAuth,
  completeRedirect,
} from "./helpers/connector-oauth-client";
import { createHash, randomBytes, randomUUID } from "node:crypto";
import {
  connectorAccountsContract,
  type ConnectorAccountMutationIntent,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { builtinConnectorOpenIdStartContract } from "@okouai/api-contracts/contracts/connectors";
import { builtinConnectorsSlugCallbackContract } from "@okouai/api-contracts/contracts/connectors-slug-callback";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { connectorOAuthCompletionRoutes } from "../connector-oauth-completion";
import { connectorAccountRoutes } from "../connector-accounts";
import { builtinConnectorsRoutes } from "../connectors";
import { builtinConnectorsSlugCallbackRoutes } from "../connectors-slug-callback";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const STEAM_ID = "76561198000000000";
const STEAM_ENDPOINT = "https://steamcommunity.com/openid/login";
const STEAM_TARGET = { kind: "builtin", connectorSlug: "steam" } as const;

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return headers;
}

/** Steam's check_authentication answer; flip `valid` to model Steam rejecting assertions. */
function steamVerifies() {
  const verification = { valid: true, requests: 0 };
  server.use(
    http.post(STEAM_ENDPOINT, () => {
      verification.requests++;
      return HttpResponse.text(
        `ns:http://specs.openid.net/auth/2.0\nis_valid:${String(verification.valid)}\n`,
      );
    }),
  );
  return verification;
}

function startRequest(
  actor: ApiTestUser,
  account: ConnectorAccountMutationIntent,
  nativeCallback?: "ios-https" | "android-https",
  proofHash?: string,
) {
  return startOAuth(
    context,
    ({ extraHeaders, completion }) => {
      return setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorOpenIdStartContract,
      ).start({
        extraHeaders,
        params: { connectorSlug: "steam" },
        headers: signIn(actor),
        body: {
          authMethod: "openid",
          completion: proofHash ? { mode: "native", proofHash } : completion,
          account,
          ...(nativeCallback ? { nativeCallback } : {}),
        },
      });
    },
    {
      native: !!nativeCallback,
      login: () => {
        return signIn(actor);
      },
    },
  );
}

async function start(
  actor: ApiTestUser,
  account: ConnectorAccountMutationIntent = { intent: "add" },
  nativeCallback?: "ios-https" | "android-https",
) {
  const response = await accept(
    startRequest(actor, account, nativeCallback),
    [200],
  );
  return response.body;
}

/** The signed `id_res` assertion Steam sends back to the advertised return URL. */
function steamAssertion(authorizationUrl: string) {
  const returnTo = new URL(authorizationUrl).searchParams.get(
    "openid.return_to",
  );
  const state = returnTo ? new URL(returnTo).searchParams.get("state") : null;
  if (!returnTo || !state) {
    throw new Error("Expected a Steam return URL with state");
  }
  const claimedId = `https://steamcommunity.com/openid/id/${STEAM_ID}`;
  return {
    state,
    "openid.ns": "http://specs.openid.net/auth/2.0",
    "openid.mode": "id_res",
    "openid.op_endpoint": STEAM_ENDPOINT,
    "openid.claimed_id": claimedId,
    "openid.identity": claimedId,
    "openid.return_to": returnTo,
    "openid.response_nonce": `2026-11-26T05:00:00Z${randomUUID()}`,
    "openid.assoc_handle": "1234567890",
    "openid.signed":
      "signed,op_endpoint,claimed_id,identity,return_to,response_nonce,assoc_handle",
    "openid.sig": "c2lnbmVkLWJ5LXN0ZWFt",
  };
}

function callbackClient() {
  return setupApp({ context, routes: builtinConnectorsSlugCallbackRoutes })(
    builtinConnectorsSlugCallbackContract,
  );
}

async function browserCallback(authorizationUrl: string) {
  return await accept(
    completeOAuth(context, STEAM_TARGET, steamAssertion(authorizationUrl)),
    [200],
  );
}

function completionRequest(actor: ApiTestUser, attemptId: string) {
  return setupApp({ context, routes: connectorAccountRoutes })(
    connectorAccountsContract,
  ).oauthCompletion({
    headers: signIn(actor),
    params: { attemptId },
    query: STEAM_TARGET,
  });
}

async function connectSteam(actor: ApiTestUser) {
  const started = await start(actor);
  await browserCallback(started.authorizationUrl);
  return await connectors.readDefaultBuiltinAccount(actor, "steam");
}

async function boundSteamAttempt() {
  mockEnv("APP_URL", "https://app.okou.ai");
  const verification = steamVerifies();
  const actor = bdd.user();
  const proof = randomBytes(32).toString("base64url");
  const started = await accept(
    startRequest(
      actor,
      { intent: "add" },
      "ios-https",
      createHash("sha256").update(proof).digest("hex"),
    ),
    [200],
  );
  const client = setupApp({
    context,
    routes: connectorOAuthCompletionRoutes,
  })(connectorOAuthCompletionContract);
  return {
    actor,
    verification,
    client,
    query: steamAssertion(started.body.authorizationUrl),
    body: {
      kind: "return",
      attemptId: started.body.oauthAttemptId,
      proof,
    } as const,
  };
}

describe("Steam OpenID connector", () => {
  it("checks the bound OpenID purpose and assertion before consuming the Steam attempt", async () => {
    const { actor, client, query, body, verification } =
      await boundSteamAttempt();
    const headers = signIn(actor);
    await accept(
      client.submitReturn({
        body: {
          target: STEAM_TARGET,
          query: { state: query.state, code: "wrong-purpose" },
        },
      }),
      [400],
    );
    const { "openid.response_nonce": _nonce, ...withoutNonce } = query;
    const mismatches: Record<string, string>[] = [
      withoutNonce,
      { ...query, "openid.assoc_handle": "" },
      { ...query, "openid.return_to": "https://other.example" },
      { ...query, "openid.op_endpoint": "https://other.example/openid" },
      { ...query, "openid.realm": "https://other.example/" },
      {
        state: query.state,
        "openid.mode": "cancel",
        "openid.return_to": "https://other.example",
      },
    ];
    for (const mismatch of mismatches) {
      const invalid = await accept(
        client.submitReturn({
          body: { target: STEAM_TARGET, query: mismatch },
        }),
        [200],
      );
      await accept(
        client.complete({
          headers,
          body: { ...body, ticket: invalid.body.ticket },
        }),
        [400],
      );
    }
    expect(verification.requests).toBe(0);
    await accept(completionRequest(actor, body.attemptId), [404]);
    const staged = await accept(
      client.submitReturn({ body: { target: STEAM_TARGET, query } }),
      [200],
    );
    const complete = () => {
      return accept(
        client.complete({
          headers,
          body: { ...body, ticket: staged.body.ticket },
        }),
        [200, 400],
      );
    };
    const results = await Promise.all([complete(), complete()]);
    expect(
      results
        .map(({ status }) => {
          return status;
        })
        .sort(),
    ).toStrictEqual([200, 400]);
    expect(
      results.find(({ status }) => {
        return status === 200;
      })?.body,
    ).toMatchObject({ status: "success" });
    expect(verification.requests).toBe(1);
    await accept(completionRequest(actor, body.attemptId), [200]);
  });

  it("accepts a Steam browser cancellation without assertion fields and retires the pending return", async () => {
    const { actor, client, query, body, verification } =
      await boundSteamAttempt();
    const pending = await accept(
      client.submitReturn({ body: { target: STEAM_TARGET, query } }),
      [200],
    );
    const redirect = await accept(
      callbackClient().callback({
        params: { connectorSlug: "steam" },
        query: {
          state: query.state,
          "openid.ns": query["openid.ns"],
          "openid.mode": "cancel",
        },
        headers: {},
      }),
      [307],
    );
    const location = new URL(redirect.headers.get("location") ?? "");
    const ticket = new URLSearchParams(location.hash.slice(1)).get("ticket");
    if (!ticket) {
      throw new Error("Missing Steam cancellation ticket");
    }
    const headers = signIn(actor);
    const cancelled = await accept(
      client.complete({ headers, body: { ...body, ticket } }),
      [200],
    );
    expect(cancelled.body).toStrictEqual({
      status: "error",
      message: "Connector authorization cancelled",
    });
    await accept(
      client.complete({
        headers,
        body: { ...body, ticket: pending.body.ticket },
      }),
      [400],
    );
    expect(verification.requests).toBe(0);
    await accept(completionRequest(actor, body.attemptId), [404]);
  });

  it("connectors-openid.bdd-001 returns the native attempt after Steam verifies the assertion", async () => {
    mockEnv("APP_URL", "https://app.okou.ai");
    steamVerifies();
    const member = bdd.user();

    const started = await start(member, { intent: "add" }, "ios-https");
    const callback = await browserCallback(started.authorizationUrl);

    expect(started.nativeCallbackUrl).toBe(
      `https://app.okou.ai/native/connector-authorization?attemptId=${started.oauthAttemptId}`,
    );
    expect(callback.body).toMatchObject({
      status: "success",
      nativeAppReturn: {
        platform: "ios",
        attemptId: started.oauthAttemptId,
        httpsHost: "app.okou.ai",
      },
    });
  });

  it("redirects an Android Steam OpenID callback directly to the verified App Link URL", async () => {
    mockEnv("APP_URL", "https://app.okou.ai");
    steamVerifies();
    const member = bdd.user();

    const started = await start(member, { intent: "add" }, "android-https");
    expect(started.nativeCallbackUrl).toBe(
      `https://app.okou.ai/native/connector-authorization?attemptId=${started.oauthAttemptId}&platform=android`,
    );

    const direct = await accept(
      callbackClient().callback({
        params: { connectorSlug: "steam" },
        query: steamAssertion(started.authorizationUrl),
        headers: {},
      }),
      [307],
    );
    const result = await accept(
      completeRedirect(
        context,
        direct,
        started.oauthAttemptId,
        started.nativeCallbackUrl,
      ),
      [200],
    );
    expect(result.body.status).toBe("success");
    expect(direct.headers.get("cache-control")).toBe("no-store");
    expect(direct.headers.get("referrer-policy")).toBe("no-referrer");
  });

  it("connectors-openid.bdd-003 stores the verified SteamID from the callback", async () => {
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    steamVerifies();
    const member = bdd.user();

    const started = await start(member);
    const authorization = new URL(started.authorizationUrl);
    await browserCallback(started.authorizationUrl);
    const account = await connectors.readDefaultBuiltinAccount(member, "steam");
    const completion = await accept(
      completionRequest(member, started.oauthAttemptId),
      [200],
    );

    expect(`${authorization.origin}${authorization.pathname}`).toBe(
      STEAM_ENDPOINT,
    );
    expect(authorization.searchParams.get("openid.realm")).toBe(
      "https://api.okou.ai/",
    );
    expect(authorization.searchParams.get("openid.return_to")).toMatch(
      /^https:\/\/api\.okou\.ai\/api\/connectors\/steam\/callback\?state=[0-9a-f]{64}$/u,
    );
    expect(completion.body).toStrictEqual({ connectionId: account.id });
    expect(account).toMatchObject({
      target: STEAM_TARGET,
      authMethod: "openid",
      connectionStatus: "connected",
      externalId: STEAM_ID,
      externalUsername: STEAM_ID,
      oauthScopes: [],
    });
  });

  it("connectors-openid.bdd-004 keeps the active account until a verified replacement succeeds", async () => {
    const verification = steamVerifies();
    const member = bdd.user();
    const original = await connectSteam(member);

    const pendingAdd = await start(member);
    const pendingCompletion = await accept(
      completionRequest(member, pendingAdd.oauthAttemptId),
      [404],
    );
    await expect(
      connectors.readDefaultBuiltinAccount(member, "steam"),
    ).resolves.toStrictEqual(original);
    verification.valid = false;
    const rejected = await browserCallback(pendingAdd.authorizationUrl);
    await expect(
      connectors.readDefaultBuiltinAccount(member, "steam"),
    ).resolves.toStrictEqual(original);

    verification.valid = true;
    const reconnect = await start(member, {
      intent: "reconnect",
      connectionId: original.id,
    });
    const pendingReconnect = await accept(
      completionRequest(member, reconnect.oauthAttemptId),
      [404],
    );
    await expect(
      connectors.readDefaultBuiltinAccount(member, "steam"),
    ).resolves.toStrictEqual(original);
    await browserCallback(reconnect.authorizationUrl);
    const replaced = await connectors.readDefaultBuiltinAccount(
      member,
      "steam",
    );
    const reconnected = await accept(
      completionRequest(member, reconnect.oauthAttemptId),
      [200],
    );

    expect(pendingCompletion.status).toBe(404);
    expect(rejected.body).toMatchObject({
      status: "error",
      message: "OpenID authorization failed. Please try again.",
    });
    expect(pendingReconnect.body.error.message).toBe(
      "OAuth completion not found",
    );
    expect(replaced.id).toBe(original.id);
    expect(replaced.externalId).toBe(STEAM_ID);
    expect(reconnected.body).toStrictEqual({ connectionId: original.id });
  });

  it("connectors-openid.bdd-005 rejects reconnecting another user's account", async () => {
    steamVerifies();
    const owner = bdd.user();
    const other = bdd.user({ orgId: owner.orgId });
    const original = await connectSteam(owner);
    const before = await connectors.listBuiltinConnectorAccounts(
      owner,
      "steam",
    );

    const response = await accept(
      startRequest(other, { intent: "reconnect", connectionId: original.id }),
      [404],
    );

    expect(response.body).toStrictEqual({
      error: { code: "NOT_FOUND", message: "Connector account not found" },
    });
    await expect(
      connectors.listBuiltinConnectorAccounts(owner, "steam"),
    ).resolves.toStrictEqual(before);
  });
});
