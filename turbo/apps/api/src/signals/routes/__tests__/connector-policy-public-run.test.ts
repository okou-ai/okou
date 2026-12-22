import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  connectorCheckContract,
  type ConnectorCheckRequestBody,
} from "@okouai/api-contracts/contracts/connector-check";
import {
  connectorPermissionsContract,
  type ApplyConnectorPermissions,
} from "@okouai/api-contracts/contracts/connector-permissions";
import { mcpConnectorsContract } from "@okouai/api-contracts/contracts/mcp-connectors";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { connectorAccountRoutes } from "../connector-accounts";
import { connectorCheckRoutes } from "../connector-check";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { mcpConnectorsRoutes } from "../mcp-connectors";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  manualHttpCustomConnectorCreateBody,
  mockAutomaticMcpOAuthProvider,
} from "./helpers/api-bdd-connectors";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const connectors = createConnectorBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const diagnostic = setupApp({ context, routes: connectorCheckRoutes })(
  connectorCheckContract,
);
const grants = setupApp({ context, routes: connectorPermissionsRoutes })(
  connectorPermissionsContract,
);
const reap = { kind: "builtin", connectorSlug: "reap" } as const;
const cloudflare = { kind: "builtin", connectorSlug: "cloudflare" } as const;

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function grant(
  actor: ApiTestUser,
  target: ApplyConnectorPermissions["target"],
  rules: ApplyConnectorPermissions["grants"],
) {
  const saved = await accept(
    grants.apply({
      headers: session(actor),
      body: { target, mode: "patch", grants: rules },
    }),
    [200],
  );
  return saved.body.grants;
}

async function launch(
  owner: Awaited<ReturnType<typeof publicChatActor>>,
  prompt: string,
) {
  const run = await owner.sendChatRun(owner.actor, { prompt });
  const input = await owner.executionInput(run.runId);
  const auth = { authorization: `Bearer ${okouTokenFromExecution(input)}` };
  function check(body: ConnectorCheckRequestBody, includeRunAccount = false) {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    return accept(
      diagnostic.check({
        headers: auth,
        body,
        query: includeRunAccount ? { includeRunAccount: "true" } : {},
      }),
      [200],
    );
  }
  async function finish() {
    await callbacks.requestAgentComplete(
      {
        runId: run.runId,
        exitCode: 0,
        completion: {},
      },
      { authorization: `Bearer ${input.sandboxToken}` },
      [200],
    );
    await flushApiTasksForTest();
  }
  return { run, input, auth, check, finish };
}

function matchPermission(
  name: string,
  outcome: "allow" | "deny",
  basis: "allow-list" | "deny-list" | "unknown-policy" = "deny-list",
) {
  return {
    kind: "matched",
    permissions: [{ name, policy: { outcome, basis } }],
  };
}

test(
  "connector-check-014 follows the current Reap account and keeps the shared read denial in an active Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const actor = owner.actor;
    const first = "https://first-reap.example.org";
    const moved = "https://moved-reap.example.org";
    const after = "https://default-reap.example.org";
    const initial = await connectors.connectManualGrant(
      actor,
      "reap",
      "api-token",
      { apiKey: "synthetic-original", apiBaseUrl: first },
    );
    const scene = await launch(owner, "Read the current Reap account policy");
    await grant(actor, reap, [{ permission: "read", action: "deny" }]);
    function check(base: string, connectorSlug = "reap") {
      return scene.check({
        mode: "url",
        url: `${base}/users`,
        method: "GET",
        connectorSlug,
      });
    }
    const original = (await check(first)).body;
    expect(original).toMatchObject({
      outcome: "resolved",
      base: first,
      connector: { target: reap, visibility: "available" },
      environmentNames: ["REAP_API_KEY"],
      permission: matchPermission("read", "deny"),
    });
    const accounts = setupApp({ context, routes: connectorAccountRoutes })(
      connectorAccountsContract,
    );
    const inspection = await accept(
      accounts.inspect({
        headers: scene.auth,
        body: { selections: [{ target: reap, connectionId: initial.id }] },
        query: {},
      }),
      [200],
    );
    const [allowedChatAccount] = inspection.body.results;
    expect(allowedChatAccount).toMatchObject({
      kind: "available",
      connectionId: initial.id,
      connectionStatus: "connected",
    });
    expect(original).not.toHaveProperty("allowedChatAccount");
    const request: ConnectorCheckRequestBody = {
      mode: "url",
      url: `${first}/users`,
      method: "GET",
      includeCustomConnectors: true,
    };
    const enriched = await scene.check(request, true);
    expect(enriched.body).toStrictEqual({ ...original, allowedChatAccount });
    const stored = await accept(
      diagnostic.check({
        headers: session(actor),
        body: request,
        query: { includeRunAccount: "true" },
      }),
      [200],
    );
    expect(stored.body).toMatchObject({
      outcome: "resolved",
      run: { status: "not-scoped" },
    });
    expect(stored.body).not.toHaveProperty("allowedChatAccount");
    function checkEnvironment(environmentName: string) {
      return scene.check({
        mode: "environment",
        environmentName,
        permission: "read",
      });
    }
    expect((await checkEnvironment("GH_TOKEN")).body).toMatchObject({
      outcome: "resolved",
      connector: { target: { kind: "builtin", connectorSlug: "github" } },
      run: { status: "not-configured" },
      permission: { outcome: "unavailable", basis: "connector-not-configured" },
    });
    expect((await checkEnvironment("REAP_API_KEY")).body).toMatchObject({
      outcome: "resolved",
      connector: { target: reap },
      run: { status: "configured", bases: [first] },
      permission: { outcome: "deny", basis: "deny-list" },
    });
    expect((await check(first, "not-a-real-connector")).body).toStrictEqual({
      outcome: "unknown-connector",
    });
    expect((await check(first, "github")).body).toMatchObject({
      outcome: "connector-mismatch",
      connector: { target: reap },
    });
    expect(
      (await check("https://api.github.com", "github")).body,
    ).toStrictEqual({
      outcome: "no-match",
      scope: "run",
    });
    await connectors.connectManualGrant(
      actor,
      "reap",
      "api-token",
      { apiKey: "synthetic-moved", apiBaseUrl: moved },
      {
        intent: "reconnect",
        connectionId: initial.id,
      },
    );
    const other = await connectors.connectManualGrant(
      actor,
      "reap",
      "api-token",
      { apiKey: "synthetic-other", apiBaseUrl: after },
    );
    await connectors.setDefaultBuiltinConnectorAccount(actor, "reap", other.id);
    const switched = await scene.check(
      {
        mode: "environment",
        environmentName: "REAP_API_KEY",
        permission: "read",
      },
      true,
    );
    expect(switched.body).toMatchObject({
      allowedChatAccount: {
        kind: "available",
        target: reap,
        connectionId: other.id,
      },
      run: { status: "configured", bases: [after] },
      permission: { outcome: "deny", basis: "deny-list" },
    });
    expect((await check(first)).body).toMatchObject({
      outcome: "no-match",
      scope: "run",
    });
    const discovered = await scene.check({
      mode: "url",
      method: "GET",
      url: `${after}/users`,
      includeCustomConnectors: true,
    });
    expect(discovered.body).toStrictEqual((await check(after)).body);
    expect(discovered.body).toMatchObject({
      outcome: "resolved",
      base: after,
      run: { status: "configured", bases: [after] },
      permission: matchPermission("read", "deny"),
    });
    expect((await checkEnvironment("REAP_API_KEY")).body).toMatchObject({
      outcome: "resolved",
      connector: { target: reap },
      run: { status: "configured", bases: [after] },
      permission: { outcome: "deny", basis: "deny-list" },
    });
    await scene.finish();
  },
);

test(
  "connector-check-015 reevaluates the Cloudflare write grant at its recorded expiry",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, {
      stripeTransport: "http",
      clockTime: now,
      optionalEnvironmentNames: [
        "CLOUDFLARE_OAUTH_CLIENT_ID",
        "CLOUDFLARE_OAUTH_CLIENT_SECRET",
      ],
    });
    mockOptionalEnv("CLOUDFLARE_OAUTH_CLIENT_ID", "cloudflare-test-client");
    mockOptionalEnv("CLOUDFLARE_OAUTH_CLIENT_SECRET", "cloudflare-test-secret");
    server.use(
      http.post("https://dash.cloudflare.com/oauth2/token", () => {
        return HttpResponse.json({
          access_token: "synthetic-cloudflare-oauth-token",
          refresh_token: "synthetic-cloudflare-refresh-token",
          expires_in: 7200,
          token_type: "bearer",
          scope: "dns-firewall.read offline_access",
        });
      }),
      http.get("https://dash.cloudflare.com/oauth2/userinfo", () => {
        return HttpResponse.json({
          sub: "synthetic-cloudflare-user",
          email: "dns@example.test",
          preferred_username: "dns-owner",
        });
      }),
    );
    const actor = owner.actor;
    const started = await connectors.startOauth(actor, "cloudflare", "oauth");
    const state = new URL(started.authorizationUrl).searchParams.get("state");
    if (!state) {
      throw new Error("Expected Cloudflare's public authorization handoff");
    }
    const connected = await connectors.completeOauthCallbackResult(
      "cloudflare",
      { state, code: "synthetic-cloudflare-consent" },
    );
    expect(connected.body).toMatchObject({ status: "success" });
    const permission = "dns-firewall.write";
    const saved = await grant(actor, cloudflare, [
      { permission, action: "allow", expiresIn: "1h" },
    ]);
    const expiry = saved[0]?.expiresAt;
    if (!expiry) {
      throw new Error("Expected the public grant deadline");
    }
    const figma = { kind: "builtin", connectorSlug: "figma" } as const;
    await connectors.connectManualGrant(
      actor,
      figma.connectorSlug,
      "api-token",
      {
        accessToken: "synthetic-figma-token",
      },
    );
    const scene = await launch(
      owner,
      "Check authorization for a DNS Firewall write",
    );
    const request = {
      mode: "url",
      method: "POST",
      connectorSlug: "cloudflare",
      url: "https://api.cloudflare.com/client/v4/accounts/test-account/dns_firewall/clusters",
    } as const;
    const discovery = {
      mode: request.mode,
      method: request.method,
      url: request.url,
      includeCustomConnectors: true,
    } as const;
    expect(
      (await scene.check({ ...discovery, target: figma })).body,
    ).toMatchObject({
      outcome: "connector-mismatch",
      connector: { target: cloudflare },
    });
    const wrongPort = request.url.replace(".com/", ".com:8443/");
    expect(
      (await scene.check({ ...discovery, url: wrongPort })).body,
    ).toStrictEqual({
      outcome: "no-match",
      scope: "run",
    });
    expect(
      (
        await scene.check({
          ...request,
          url: wrongPort,
          connectorSlug: "github",
        })
      ).body,
    ).toStrictEqual({
      outcome: "no-match",
      scope: "run",
    });
    const allowed = await scene.check(request);
    expect((await scene.check(discovery)).body).toStrictEqual(allowed.body);
    expect(allowed.body).toMatchObject({
      outcome: "resolved",
      connector: { target: cloudflare },
      permission: matchPermission(permission, "allow", "allow-list"),
    });
    mockNow(new Date(expiry));
    expect((await scene.check(request)).body).toMatchObject({
      outcome: "resolved",
      connector: { target: cloudflare },
      permission: matchPermission(permission, "deny"),
    });
    await scene.finish();
  },
);

async function customMcp(authMode: "manual" | "none") {
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  const endpoint = "https://mcp-release.example.test/mcp";
  mockAutomaticMcpOAuthProvider(context, {
    endpoint,
    registration: "none",
    authentication: "none",
  });
  const definition = await connectors.createCustomConnector(owner.actor, {
    displayName: authMode === "manual" ? "Revocable" : "Public MCP",
    kind: "mcp",
    endpoint,
    transport: "streamable-http",
    authMode,
    fields:
      authMode === "manual"
        ? [{ key: "token", kind: "secret", label: "Token", required: true }]
        : [],
    headerInjections:
      authMode === "manual"
        ? [{ name: "Authorization", valueTemplate: "Bearer {{secrets.token}}" }]
        : [],
    queryInjections: [],
  });
  const account = await connectors.setCustomConnectorValues(
    owner.actor,
    definition.id,
    authMode === "manual"
      ? [{ key: "token", kind: "secret", value: "synthetic-mcp-token" }]
      : [],
  );
  const target = { kind: "custom", customConnectorId: definition.id } as const;
  const scene = await launch(owner, "Read tools from the connected MCP");
  return {
    ...scene,
    actor: owner.actor,
    target,
    account,
    sync() {
      return runs.syncConnectorRuntime(scene.run.runId, {
        targets: [{ ...target, baseUrlVars: {} }],
      });
    },
  };
}

test(
  "chat-connector-execution-006 removes a manually connected MCP from the running Chat after the member disables it",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await customMcp("manual");
    const connectionId = scene.account.connectionId;
    await expect(scene.sync()).resolves.toMatchObject([
      {
        target: scene.target,
        state: "available",
        accountBinding: { connectionId },
      },
    ]);
    await accept(
      setupApp({ context, routes: chatConnectorAccessRoutes })(
        chatConnectorAccessContract,
      ).updateAccountPolicy({
        headers: session(scene.actor),
        params: { connectionId },
        body: { target: scene.target, policy: "deny" },
      }),
      [200],
    );
    await expect(scene.sync()).resolves.toMatchObject([
      {
        target: scene.target,
        state: "absent",
        reason: "connector-unavailable",
      },
    ]);
    await scene.finish();
  },
);

test(
  "mcp-connectors-002 removes the public MCP from the Agent directory and runtime after deleting its sole account",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await customMcp("none");
    const client = setupApp({ context, routes: mcpConnectorsRoutes })(
      mcpConnectorsContract,
    );
    function list() {
      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      return accept(client.list({ headers: scene.auth }), [200]);
    }
    const connectionId = scene.account.connectionId;
    expect((await list()).body.connectors).toContainEqual(
      expect.objectContaining({
        connectionId,
        runtimeAvailable: true,
      }),
    );
    await expect(scene.sync()).resolves.toMatchObject([
      {
        target: scene.target,
        state: "available",
        accountBinding: { connectionId },
      },
    ]);
    await connectors.deleteCustomConnectorAccount(
      scene.actor,
      scene.target.customConnectorId,
      connectionId,
    );
    expect((await list()).body.connectors).toStrictEqual([]);
    await expect(scene.sync()).resolves.toMatchObject([
      {
        target: scene.target,
        state: "absent",
        reason: "connector-unavailable",
      },
    ]);
    await scene.finish();
  },
);

test(
  "pf-204 updates the connector check for a live Run after the member disconnects the overlapping builtin",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture: { customId?: string } = {};
    const owner = await publicChatActor(context, {
      beforeWorkspaceCleanup: async (actor) => {
        if (fixture.customId) {
          await connectors.deleteCustomConnector(actor, fixture.customId);
        }
      },
    });
    const { actor } = owner;
    const base = "https://release-reap.example.org/v1";
    await connectors.connectManualGrant(actor, "reap", "api-token", {
      apiKey: "synthetic-reap-account",
      apiBaseUrl: base,
    });
    const overlay = await connectors.createCustomConnector(
      actor,
      manualHttpCustomConnectorCreateBody({
        displayName: "Release workspace connector",
        prefixTemplates: [`${base}/`],
        permissionBundleRef: "builtin:slack@1",
      }),
    );
    fixture.customId = overlay.id;
    await connectors.setCustomConnectorValues(actor, overlay.id, [
      { key: "secret", kind: "secret", value: "synthetic-overlay-account" },
    ]);
    const live = await launch(owner, "Review the connected release tools");
    const requested = {
      mode: "url",
      method: "POST",
      url: `${base}/chat.postMessage`,
      includeCustomConnectors: true,
    } as const;
    expect((await live.check(requested)).body).toMatchObject({
      outcome: "ambiguous",
    });
    await connectors.deleteDefaultBuiltinConnectorAccount(actor, "reap");
    const after = await live.check(requested);
    expect(after.body).toMatchObject({
      outcome: "resolved",
      connector: { target: { kind: "custom", customConnectorId: overlay.id } },
    });
    expect(JSON.stringify(after.body)).not.toContain(
      "synthetic-overlay-account",
    );
    expect(
      (await live.check({ ...requested, target: reap })).body,
    ).toStrictEqual({
      outcome: "target-unavailable",
      target: reap,
      reason: "connector-unavailable",
    });
    await expect(
      runs.readThreadRunOutcome(actor, live.run.threadId, live.run.runId),
    ).resolves.toMatchObject({
      status: "running",
    });
  },
);

test(
  "connector-check-022 redacts explicit custom diagnostics, reflects permission patches, and reports ambiguous without target intent",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture: { customId?: string } = {};
    const owner = await publicChatActor(context, {
      stripeTransport: "http",
      beforeWorkspaceCleanup: async (actor) => {
        if (fixture.customId) {
          await connectors.deleteCustomConnector(actor, fixture.customId);
        }
      },
    });
    const { actor } = owner;
    const base = "https://shared-reap-custom.example.org/v1";
    const secretValue = "synthetic-custom-secret-022";
    await connectors.connectManualGrant(actor, "reap", "api-token", {
      apiKey: "synthetic-reap-account-022",
      apiBaseUrl: base,
    });
    const overlay = await connectors.createCustomConnector(
      actor,
      manualHttpCustomConnectorCreateBody({
        displayName: "Slack-rule overlay",
        prefixTemplates: [`${base}/`],
        permissionBundleRef: "builtin:slack@1",
      }),
    );
    fixture.customId = overlay.id;
    const account = await connectors.setCustomConnectorValues(
      actor,
      overlay.id,
      [{ key: "secret", kind: "secret", value: secretValue }],
    );
    const customTarget = {
      kind: "custom",
      customConnectorId: overlay.id,
    } as const;
    const live = await launch(owner, "Check explicit custom connector policy");
    const url = `${base}/chat.postMessage`;

    const before = await live.check({
      mode: "url",
      method: "POST",
      url,
      target: customTarget,
    });
    expect(before.body).toMatchObject({
      outcome: "resolved",
      connector: { target: customTarget },
      base,
      run: { status: "configured" },
      permission: matchPermission("chat:write", "deny"),
    });
    const serialized = JSON.stringify(before.body);
    expect(serialized).not.toContain(secretValue);
    expect(serialized).not.toContain(account.connectionId);
    expect(serialized).not.toContain("Bearer {{secrets.secret}}");

    await Promise.all([
      grant(actor, customTarget, [
        { permission: "chat:write", action: "allow" },
      ]),
      grant(actor, reap, [{ permission: "write", action: "deny" }]),
    ]);

    const afterExplicit = await live.check({
      mode: "url",
      method: "POST",
      url,
      target: customTarget,
    });
    expect(afterExplicit.body).toMatchObject({
      outcome: "resolved",
      connector: { target: customTarget },
      permission: matchPermission("chat:write", "allow", "allow-list"),
    });

    const sharedWithoutTarget = await live.check({
      mode: "url",
      method: "POST",
      url,
      includeCustomConnectors: true,
    });
    expect(sharedWithoutTarget.body).toMatchObject({
      outcome: "ambiguous",
      candidates: expect.arrayContaining([
        expect.objectContaining({ target: reap }),
        expect.objectContaining({ target: customTarget }),
      ]),
    });
  },
);
