import { builtinConnectorAutomaticContract } from "@okouai/api-contracts/contracts/connectors";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import {
  createConnectorBddApi,
  mockAutomaticMcpOAuthProvider,
} from "./helpers/api-bdd-connectors";
import { createFirewallApi } from "./helpers/api-bdd-firewall";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { builtinConnectorsAutomaticRoutes } from "../connectors-automatic";
import { createRouteMocks } from "./helpers/route-test";
import { automaticMcpCatalogFixture } from "./helpers/connector-automatic-catalog";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();
const mocks = createRouteMocks(context);
const connectors = createConnectorBddApi(context);
const auth = createFirewallApi(context);
const callbacks = createWebhookCallbackApi(context);
const identity = Object.freeze({
  subject: "builtin-refresh-user",
  tokenUsername: "builtin-before-refresh",
  tokenEmail: "subscriber@example.test",
});

type ProviderOptions = Omit<
  Parameters<typeof mockAutomaticMcpOAuthProvider>[1],
  "endpoint"
>;
type ResultStatus = 200 | 424 | 502;

async function start(
  options: ProviderOptions,
  variant: "oauth" | "static-headers" = "oauth",
) {
  const catalog = automaticMcpCatalogFixture(variant);
  const provider = mockAutomaticMcpOAuthProvider(context, {
    discovery: "challenge",
    initialExpiresIn: 3600,
    ...options,
    endpoint: catalog.endpoint,
  });
  const owner = await publicChatActor(context, {
    clockTime: now,
    stripeTransport: "http",
  });
  const actor = owner.actor;
  mockEnv("APP_URL", "https://app.okou.ai");
  mockEnv("OKOU_WEB_URL", "https://www.okou.ai");
  mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
  mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
  const automatic = setupApp({
    context,
    routes: builtinConnectorsAutomaticRoutes,
    baseUrl: "https://api.okou.ai",
  })(builtinConnectorAutomaticContract);
  const started = await accept(
    automatic.start({
      headers: { authorization: "Bearer clerk-session" },
      params: { connectorSlug: catalog.slug },
      body: { authMethod: "smart-connect", account: { intent: "add" } },
    }),
    [200],
  );
  if (started.body.result !== "authorization") {
    throw new Error(
      "Expected the challenged MCP endpoint's authorization handoff",
    );
  }
  const authorization = new URL(started.body.authorizationUrl);
  const state = authorization.searchParams.get("state");
  if (!state) {
    throw new Error(
      "Expected the challenged MCP endpoint's authorization state",
    );
  }
  const connected = await accept(
    automatic.callback({
      query: {
        code: "synthetic-provider-consent",
        iss: provider.issuer,
        state,
        responseMode: "json",
      },
    }),
    [200],
  );
  expect(connected.body).toMatchObject({ status: "success" });
  const account = await connectors.readDefaultBuiltinAccount(
    actor,
    catalog.slug,
  );
  const run = await owner.sendChatRun(actor, {
    prompt: "Use the connected MCP tool",
  });
  const execution = await owner.executionInput(run.runId);

  function authenticate(status: ResultStatus, forceRefresh = true) {
    return auth.requestFirewallAuth(
      { authorization: `Bearer ${execution.firewallToken}` },
      {
        authHeaders: catalog.firewallAuthHeaders,
        matchedFirewall: {
          name: catalog.slug,
          apiId: `${catalog.slug}:0`,
          base: catalog.firewallBase,
          connectorSlug: catalog.slug,
          sourceId: account.id,
          routingVariables: {},
        },
        secretConnectorMap: execution.secretConnectorMap ?? undefined,
        secretConnectorMetadataMap:
          execution.secretConnectorMetadataMap ?? undefined,
        forceRefresh,
      },
      [status],
    );
  }
  function read() {
    return connectors.readBuiltinConnectorAccount(
      actor,
      catalog.slug,
      account.id,
    );
  }
  async function finish() {
    await callbacks.requestAgentComplete(
      {
        runId: run.runId,
        exitCode: 0,
        completion: {
          cliAgentType: execution.cliAgentType,
          cliAgentSessionId: `refresh-${run.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
  }
  return {
    actor,
    catalog,
    provider,
    execution,
    account,
    authorization,
    authenticate,
    read,
    finish,
  };
}

function expectIssue(
  body: unknown,
  connector: string,
  failureReason: "upstream_provider" | "reconnect_required",
) {
  expect(body).toMatchObject({
    error: {
      code: "TOKEN_REFRESH_FAILED",
      connectors: [connector],
      failureReason,
    },
  });
}

async function refreshPrincipal(subject: string) {
  const scene = await start({
    registration: "cimd",
    identity,
    refreshIdentity: {
      subject,
      tokenUsername: "builtin-after-refresh",
      tokenEmail: identity.tokenEmail,
    },
  });
  const refreshed = await scene.authenticate(200);
  expect(refreshed.body).toMatchObject({
    headers: { Authorization: "Bearer automatic-refreshed-access-token" },
  });
  const account = await scene.read();
  await scene.finish();
  return account;
}

const refreshedPrincipal = Object.freeze({
  externalUsername: "builtin-after-refresh",
  externalEmail: identity.tokenEmail,
  connectionStatus: "connected",
  reconnectReason: null,
});

test(
  "webhooks-agent-firewall-auth-automatic-001 refreshes the label of the same verified principal",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(refreshPrincipal(identity.subject)).resolves.toMatchObject({
      ...refreshedPrincipal,
      externalId: identity.subject,
    });
  },
);

test(
  "webhooks-agent-firewall-auth-automatic-002 updates the verified principal supplied by a refreshed account",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(refreshPrincipal("builtin-other-user")).resolves.toMatchObject(
      {
        ...refreshedPrincipal,
        externalId: "builtin-other-user",
      },
    );
  },
);

test(
  "webhooks-agent-firewall-auth-automatic-003 keeps the connected principal after a plain provider rejection",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start({
      registration: "cimd",
      identity,
      refreshResponse() {
        return new HttpResponse("The provider temporarily rejected refresh", {
          status: 401,
        });
      },
    });
    expectIssue(
      (await scene.authenticate(502)).body,
      scene.catalog.slug,
      "upstream_provider",
    );
    await expect(scene.read()).resolves.toMatchObject({
      externalId: identity.subject,
      externalUsername: identity.tokenUsername,
      externalEmail: identity.tokenEmail,
      connectionStatus: "connected",
      reconnectReason: null,
    });
    await scene.finish();
  },
);

test(
  "webhooks-agent-firewall-auth-automatic-008 keeps a resource-bound account connected during a refresh outage",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const endpoint = automaticMcpCatalogFixture().endpoint;
    const resource = new URL(endpoint).origin;
    const scene = await start({
      registration: "cimd",
      resource,
      refreshError: "temporarily_unavailable",
    });
    expect(scene.authorization.searchParams.get("resource")).toBe(resource);
    expect(scene.provider.tokenBodies[0]?.get("resource")).toBe(resource);
    expectIssue(
      (await scene.authenticate(502)).body,
      scene.catalog.slug,
      "upstream_provider",
    );
    await expect(scene.read()).resolves.toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });
    await scene.finish();
  },
);

test(
  "webhooks-agent-firewall-auth-automatic-009 recovers a resource-bound refresh on the next request",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const resource = new URL(automaticMcpCatalogFixture().endpoint).origin;
    const scene = await start({
      registration: "cimd",
      resource,
      refreshResponse(attempt) {
        return attempt === 1
          ? HttpResponse.json(
              { error: "temporarily_unavailable" },
              { status: 503 },
            )
          : HttpResponse.json({
              access_token: "recovered-automatic-token",
              token_type: "Bearer",
              expires_in: 3600,
            });
      },
    });
    expectIssue(
      (await scene.authenticate(502)).body,
      scene.catalog.slug,
      "upstream_provider",
    );
    expect((await scene.authenticate(200)).body).toMatchObject({
      headers: { Authorization: "Bearer recovered-automatic-token" },
    });
    expect(scene.provider.tokenBodies.at(-1)?.get("resource")).toBe(resource);
    await scene.finish();
  },
);

test(
  "webhooks-agent-firewall-auth-automatic-010 asks for reconnection when the DCR client is rejected",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start({
      registration: "dcr",
      refreshError: "invalid_client",
    });
    expectIssue(
      (await scene.authenticate(502)).body,
      scene.catalog.slug,
      "reconnect_required",
    );
    await expect(scene.read()).resolves.toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: "authorization_expired_or_revoked",
    });
    await scene.finish();
  },
);

test(
  "webhooks-agent-firewall-auth-automatic-011 asks for reconnection after the DCR client secret expires",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const created = now();
    mockNow(created);
    const scene = await start({
      registration: "dcr",
      dcrTokenEndpointAuthMethod: "client_secret_basic",
      dcrClientSecret: "synthetic-mcp-dcr-secret",
      dcrClientSecretExpiresAt: Math.floor(created / 1000) + 60,
    });
    mockNow(created + 61_000);
    expectIssue(
      (await scene.authenticate(502)).body,
      scene.catalog.slug,
      "reconnect_required",
    );
    await expect(scene.read()).resolves.toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: "authorization_expired_or_revoked",
    });
    await scene.finish();
  },
);

test(
  "webhooks-agent-firewall-auth-automatic-013 requires reconnection after provider issuer drift",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start({ registration: "cimd" });
    const replacement = mockAutomaticMcpOAuthProvider(context, {
      registration: "cimd",
      endpoint: scene.catalog.endpoint,
      issuer: "https://replacement-issuer.example.test",
    });
    expectIssue(
      (await scene.authenticate(502)).body,
      scene.catalog.slug,
      "reconnect_required",
    );
    expect(replacement.tokenBodies).toStrictEqual([]);
    await expect(scene.read()).resolves.toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: "authorization_expired_or_revoked",
    });
    await scene.finish();
  },
);

const staticHeaders = Object.freeze({
  "X-Datadog-MCP-Toolsets": "all,cases",
  "X-Mcp-Options": "Mode=FULL; preview=v2",
});

test(
  "webhooks-agent-firewall-auth-static-headers-001 (1/2) keeps catalog headers through refresh and keeps the token out of execution input",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start({ registration: "cimd" }, "static-headers");
    expect(JSON.stringify(scene.execution)).not.toContain(
      "automatic-initial-access-token",
    );
    expect((await scene.authenticate(200, false)).body).toMatchObject({
      headers: {
        ...staticHeaders,
        Authorization: "Bearer automatic-initial-access-token",
      },
    });
    expect((await scene.authenticate(200)).body).toMatchObject({
      headers: {
        ...staticHeaders,
        Authorization: "Bearer automatic-refreshed-access-token",
      },
    });
    await scene.finish();
  },
);

test(
  "webhooks-agent-firewall-auth-static-headers-001 (2/2) stops resolving the connected headers after account deletion",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start({ registration: "cimd" }, "static-headers");
    expect((await scene.authenticate(200, false)).body).toMatchObject({
      headers: {
        ...staticHeaders,
        Authorization: "Bearer automatic-initial-access-token",
      },
    });
    await connectors.deleteBuiltinConnectorAccount(
      scene.actor,
      scene.catalog.slug,
      scene.account.id,
    );
    expect((await scene.authenticate(424)).body).toMatchObject({
      error: { code: "CONNECTOR_NOT_CONFIGURED" },
    });
    await scene.finish();
  },
);
