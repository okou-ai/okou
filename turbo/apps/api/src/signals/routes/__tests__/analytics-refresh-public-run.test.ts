import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { publicChatActor } from "./helpers/public-chat-actor";
import type { ApiTestUser } from "./helpers/api-bdd";

const context = testContext();
const connections = createConnectorBddApi(context);
const firewall = createFirewallApi(context);
const slug = "google-analytics";
const variable = "GOOGLE_ANALYTICS_TOKEN";
const tokenUrl = "https://oauth2.googleapis.com/token";

function googleToken(accessToken: string, refreshToken?: string) {
  return HttpResponse.json({
    access_token: accessToken,
    refresh_token: refreshToken,
    token_type: "Bearer",
    expires_in: 3600,
    scope: "https://www.googleapis.com/auth/analytics.readonly",
  });
}

async function link(
  actor: ApiTestUser,
  identity: string,
  accessToken: string,
  refreshToken: string,
  intent?: ConnectorAccountMutationIntent,
) {
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_ID", "analytics-client");
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", "analytics-client-secret");
  server.use(
    http.post(tokenUrl, async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      if (form.get("grant_type") !== "authorization_code") {
        return HttpResponse.json(
          { error: "unsupported_grant_type" },
          { status: 400 },
        );
      }
      return googleToken(accessToken, refreshToken);
    }),
    http.get("https://www.googleapis.com/oauth2/v2/userinfo", () => {
      return HttpResponse.json({
        id: identity,
        name: identity,
        email: `${identity}@example.test`,
      });
    }),
  );
  const started = await connections.startOauth(actor, slug, "oauth", intent);
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error(
      "Google Analytics account authorization must issue OAuth state",
    );
  }
  const result = await connections.completeOauthCallbackResult(slug, {
    code: `authorize-${identity}`,
    state,
  });
  expect(result.body.status).toBe("success");
  const accounts = await connections.listBuiltinConnectorAccounts(actor, slug);
  const account = accounts.find(({ externalEmail }) => {
    return externalEmail === `${identity}@example.test`;
  });
  if (!account) {
    throw new Error("Expected the newly connected Analytics account");
  }
  return account;
}

function refreshWith(resolve: (refreshToken: string | null) => Response) {
  server.use(
    http.post(tokenUrl, async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      return resolve(form.get("refresh_token"));
    }),
  );
}

function inject(
  headers: { authorization: string },
  accountId: string,
  forceRefresh: boolean,
  expected: 200 | 502,
) {
  return firewall.requestFirewallAuth(
    headers,
    {
      authHeaders: { Authorization: `Bearer ${secretTemplate(variable)}` },
      secretConnectorMap: { [variable]: slug },
      secretConnectorMetadataMap: {
        [variable]: { sourceType: "connector", sourceId: accountId },
      },
      forceRefresh,
    },
    [expected],
  );
}

function failure(failureReason: "upstream_provider" | "reconnect_required") {
  return {
    error: { code: "TOKEN_REFRESH_FAILED", failureReason, connectors: [slug] },
  };
}

function credential(token: string) {
  return { headers: { Authorization: `Bearer ${token}` } };
}

async function quietRecovery(subtype: "invalid_rapt" | undefined) {
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  const { actor } = owner;
  const first = await link(
    actor,
    "original",
    "original-access",
    "original-refresh",
  );
  const sibling = await link(
    actor,
    "sibling",
    "sibling-access",
    "sibling-refresh",
  );
  const run = await owner.sendChatRun(actor, {
    prompt: "Read analytics for my connected account",
  });
  const execution = await owner.executionInput(run.runId);
  const headers = { authorization: `Bearer ${execution.firewallToken}` };
  expect(execution.secretConnectorMetadataMap?.[variable]).toStrictEqual({
    sourceType: "connector",
    sourceId: first.id,
  });
  const reason = subtype
    ? "provider_session_expired"
    : "authorization_expired_or_revoked";
  const attempts: (string | null)[] = [];
  refreshWith((key) => {
    attempts.push(key);
    return HttpResponse.json(
      { error: "invalid_grant", error_subtype: subtype },
      { status: 400 },
    );
  });

  expect((await inject(headers, first.id, true, 502)).body).toMatchObject(
    failure("reconnect_required"),
  );
  await connections.setDefaultBuiltinConnectorAccount(actor, slug, sibling.id);
  expect((await inject(headers, first.id, false, 502)).body).toMatchObject(
    failure("reconnect_required"),
  );
  expect((await inject(headers, first.id, true, 502)).body).toMatchObject(
    failure("reconnect_required"),
  );
  expect((await inject(headers, sibling.id, false, 200)).body).toMatchObject(
    credential("sibling-access"),
  );
  expect(attempts).toStrictEqual([
    "original-refresh",
    "original-refresh",
    "original-refresh",
  ]);
  const [firstStatus, siblingStatus] = await Promise.all([
    connections.readBuiltinConnectorAccount(actor, slug, first.id),
    connections.readBuiltinConnectorAccount(actor, slug, sibling.id),
  ]);
  expect(firstStatus).toMatchObject({
    connectionStatus: "reconnect-required",
    reconnectReason: reason,
  });
  expect(siblingStatus).toMatchObject({ connectionStatus: "connected" });

  refreshWith((key) => {
    expect(key).toBe("original-refresh");
    return googleToken("analytics-recovered-without-reconnect");
  });
  const recovered = await inject(headers, first.id, false, 200);
  await expect(
    connections.readBuiltinConnectorAccount(actor, slug, first.id),
  ).resolves.toMatchObject({ connectionStatus: "connected" });
  return recovered.body;
}

async function repairsAuthorization(subtype: "invalid_rapt" | undefined) {
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  const { actor } = owner;
  const first = await link(
    actor,
    "original",
    "original-access",
    "original-refresh",
  );
  const run = await owner.sendChatRun(actor, {
    prompt: "Use the Analytics account after reconnecting",
  });
  const execution = await owner.executionInput(run.runId);
  const headers = { authorization: `Bearer ${execution.firewallToken}` };
  expect(execution.secretConnectorMetadataMap?.[variable]).toStrictEqual({
    sourceType: "connector",
    sourceId: first.id,
  });
  refreshWith((key) => {
    expect(key).toBe("original-refresh");
    return HttpResponse.json(
      { error: "invalid_grant", error_subtype: subtype },
      { status: 400 },
    );
  });
  expect((await inject(headers, first.id, true, 502)).body).toMatchObject(
    failure("reconnect_required"),
  );
  const reconnected = await link(
    actor,
    "original",
    "analytics-reconnected",
    "new-refresh",
    {
      intent: "reconnect",
      connectionId: first.id,
    },
  );
  expect(reconnected).toMatchObject({
    id: first.id,
    connectionStatus: "connected",
    reconnectReason: null,
  });
  expect((await inject(headers, first.id, false, 200)).body).toMatchObject(
    credential("analytics-reconnected"),
  );
  refreshWith((key) => {
    expect(key).toBe("new-refresh");
    return googleToken("analytics-refreshed");
  });
  return (await inject(headers, first.id, true, 200)).body;
}

async function transientRecovery(kind: "unknown" | "outage") {
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  const { actor } = owner;
  const account = await link(
    actor,
    "temporary",
    "initial-access",
    "initial-refresh",
  );
  const run = await owner.sendChatRun(actor, {
    prompt: "Read analytics for my connected account",
  });
  const execution = await owner.executionInput(run.runId);
  const headers = { authorization: `Bearer ${execution.firewallToken}` };
  expect(execution.secretConnectorMetadataMap?.[variable]).toStrictEqual({
    sourceType: "connector",
    sourceId: account.id,
  });
  const reason =
    kind === "unknown" ? "reconnect_required" : "upstream_provider";
  if (kind === "outage") {
    context.mocks.signalTimers.delay.mockImplementation((_ms, options) => {
      options?.signal?.throwIfAborted();
      return Promise.resolve();
    });
  }
  const attempts: (string | null)[] = [];
  refreshWith((key) => {
    attempts.push(key);
    return kind === "unknown"
      ? HttpResponse.json(
          { error: "invalid_grant", error_subtype: "unknown_policy" },
          { status: 400 },
        )
      : HttpResponse.json({ error: "server_error" }, { status: 503 });
  });
  expect((await inject(headers, account.id, true, 502)).body).toMatchObject(
    failure(reason),
  );
  expect((await inject(headers, account.id, true, 502)).body).toMatchObject(
    failure(reason),
  );
  expect(attempts).toStrictEqual(
    kind === "unknown"
      ? ["initial-refresh", "initial-refresh"]
      : [
          "initial-refresh",
          "initial-refresh",
          "initial-refresh",
          "initial-refresh",
          "initial-refresh",
          "initial-refresh",
        ],
  );
  await expect(
    connections.readBuiltinConnectorAccount(actor, slug, account.id),
  ).resolves.toMatchObject({ reconnectReason: null });
  refreshWith((key) => {
    expect(key).toBe("initial-refresh");
    return googleToken("analytics-recovered");
  });
  return (await inject(headers, account.id, true, 200)).body;
}

test(
  "webhooks-agent-firewall-auth-google-analytics-002 (1/2) recovers the exact account after its provider session expires",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(quietRecovery("invalid_rapt")).resolves.toMatchObject(
      credential("analytics-recovered-without-reconnect"),
    );
  },
);

test(
  "webhooks-agent-firewall-auth-google-analytics-003 reports a reconnect request without an invented reason for Google's unknown subtype",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(transientRecovery("unknown")).resolves.toMatchObject(
      credential("analytics-recovered"),
    );
  },
);

test(
  "webhooks-agent-firewall-auth-google-analytics-005 reports provider unavailability and returns the recovered Analytics credential",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(transientRecovery("outage")).resolves.toMatchObject(
      credential("analytics-recovered"),
    );
  },
);

test(
  "webhooks-agent-firewall-auth-google-analytics-002 (2/2) refreshes with the newly issued Google credential after the provider session expires",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(repairsAuthorization("invalid_rapt")).resolves.toMatchObject(
      credential("analytics-refreshed"),
    );
  },
);

test(
  "webhooks-agent-firewall-auth-google-analytics-001 (1/2) marks the invalid_grant account reconnect-required while keeping its sibling working and recovers on a quiet retry",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(quietRecovery(undefined)).resolves.toMatchObject(
      credential("analytics-recovered-without-reconnect"),
    );
  },
);

test(
  "webhooks-agent-firewall-auth-google-analytics-001 (2/2) uses the newly issued Google Analytics credential after reconnecting an invalid_grant account",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(repairsAuthorization(undefined)).resolves.toMatchObject(
      credential("analytics-refreshed"),
    );
  },
);
