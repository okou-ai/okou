import { randomUUID } from "node:crypto";
import { cloudflareAccessContract } from "@okouai/api-contracts/contracts/cloudflare-access";
import type { CustomConnectorNetworkIntent } from "@okouai/api-contracts/validators/custom-connector-network";

import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { HttpResponse, http } from "msw";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { cloudflareAccessRoutes } from "../cloudflare-access";
import { createBddApi } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockCustomConnectorOAuth2Provider,
  mockAutomaticMcpOAuthProvider,
  type OAuthIdentityFixtureOptions,
} from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createPublicFirewallFixture,
  type PublicFirewallFixture,
} from "./helpers/public-firewall-fixture";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);

async function setupCustomOAuthFirewall(
  mode: "configured" | "automatic",
  refreshResponse:
    ((attempt: number) => Response | Promise<Response>) | undefined,
  identity: {
    readonly initial?: OAuthIdentityFixtureOptions;
    readonly refresh?: OAuthIdentityFixtureOptions;
  },
  publicFixture: PublicFirewallFixture,
  setupOptions: {
    readonly registration?: "cimd" | "dcr";
    readonly dcrClientSecretExpiresAt?: number;
    readonly protectedIssuer?: boolean;
    readonly configuredClient?: {
      readonly clientId: string;
      readonly clientSecret: string;
      readonly tokenEndpointAuthMethod:
        "client_secret_basic" | "client_secret_post";
      readonly refreshToken: string;
    };
  } = {},
) {
  const {
    configuredClient = {
      clientId: "custom-refresh-client",
      clientSecret: "custom-refresh-secret",
      tokenEndpointAuthMethod: "client_secret_post",
      refreshToken: "custom-oauth-refresh-token",
    },
    ...automaticOptions
  } = setupOptions;
  mockEnv("APP_URL", "https://app.okou.ai");
  mockEnv("OKOU_WEB_URL", "https://www.okou.ai");
  const endpoint = `https://${randomUUID()}.example.test/mcp/`;
  const provider =
    mode === "automatic"
      ? mockAutomaticMcpOAuthProvider(context, {
          registration: "cimd",
          ...automaticOptions,
          ...(automaticOptions.protectedIssuer
            ? { endpoint, tokenEndpoint: `${endpoint}token` }
            : {}),
          initialExpiresIn: 3600,
          ...(refreshResponse ? { refreshResponse } : {}),
          ...(identity.initial ? { identity: identity.initial } : {}),
          ...(identity.refresh ? { refreshIdentity: identity.refresh } : {}),
        })
      : mockCustomConnectorOAuth2Provider(context, {
          initialExpiresIn: 3600,
          ...(refreshResponse ? { refreshResponse } : {}),
          ...(identity.initial ? { identity: identity.initial } : {}),
          ...(identity.refresh ? { refreshIdentity: identity.refresh } : {}),
          identityAudience: configuredClient.clientId,
          initialRefreshToken: configuredClient.refreshToken,
        });
  const bdd = createBddApi(context);
  const fw = createFirewallApi(context);
  const runs = createRunsApi(context);
  const connectors = createConnectorBddApi(context);
  const actor = publicFixture.actor;
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const runnerGroup = await runs.configureRunnerGroup();
  context.mocks.ably.publish.mockResolvedValue(undefined);
  await publicFixture.fund();
  await runs.ensurePersonalSubscriptionModel(actor);

  const run = await runs.createThreadRun(actor, {
    prompt: "resolve custom OAuth firewall auth",
  });
  publicFixture.registerRun(run.runId);
  await runs.heartbeatRunner(runnerGroup);
  const execution = await runs.executionInput(run.runId);
  publicFixture.registerExecution(run.runId, execution.sandboxToken);
  const headers = { authorization: `Bearer ${execution.firewallToken}` };
  const connector = await connectors.createCustomConnector(
    actor,
    "endpoint" in provider
      ? {
          kind: "mcp",
          displayName: "Automatic OAuth refresh",
          endpoint: provider.endpoint,
          transport: "streamable-http",
          fields: [],
          headerInjections: [],
          queryInjections: [],
          authMode: "automatic",
        }
      : {
          displayName: "Custom OAuth refresh",
          prefixTemplates: [
            automaticOptions.protectedIssuer
              ? `${new URL(provider.tokenUrl).origin}/`
              : `https://${randomUUID()}.example.test/v1/`,
          ],
          fields: [],
          headerInjections: [
            {
              name: "Authorization",
              valueTemplate: "Bearer {{oauth.access_token}}",
            },
          ],
          queryInjections: [],
          authMode: "oauth",
          oauthConfig: {
            providerAdapter: "standard",
            clientId: configuredClient.clientId,
            clientSecret: configuredClient.clientSecret,
            authorizationUrl: provider.authorizationUrl,
            tokenUrl: provider.tokenUrl,
            tokenEndpointAuthMethod: configuredClient.tokenEndpointAuthMethod,
            pkceMethod: "none",
            scopes: ["read"],
            authorizationParams: {},
          },
        },
  );
  const ownedAccountIds = publicFixture.registerCustomConnector(connector.id);
  async function connect(mutation: ConnectorAccountMutationIntent) {
    const previous = await connectors.listCustomConnectorAccounts(
      actor,
      connector.id,
    );
    const url = await connectors.startCustomConnectorOAuth2(
      actor,
      connector.id,
      mutation,
    );
    const state = new URL(url).searchParams.get("state");
    if (!state) {
      throw new Error("Expected custom OAuth authorization state");
    }
    const callback =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        code: randomUUID(),
        state,
        ...("issuer" in provider ? { iss: provider.issuer } : {}),
      });
    expect(callback.body.status).toBe("success");
    const accounts = await connectors.listCustomConnectorAccounts(
      actor,
      connector.id,
    );
    const account = accounts.find((candidate) => {
      return mutation.intent === "reconnect"
        ? candidate.id === mutation.connectionId
        : !previous.some((old) => {
            return old.id === candidate.id;
          });
    });
    if (!account) {
      throw new Error("Expected authorized custom OAuth account");
    }
    ownedAccountIds.add(account.id);
    return account;
  }
  function request(
    connectionId: string,
    forceRefresh: boolean,
    networkAdmission = false,
    intent: CustomConnectorNetworkIntent = { kind: "direct" },
  ) {
    const internalName = `custom_connector_${connector.id.replaceAll("-", "")}`;
    const secretKey = `CUSTOM_${connector.id.replaceAll("-", "")}_S___OAUTH_ACCESS_TOKEN`;
    return fw.requestFirewallAuth(
      headers,
      {
        authHeaders: networkAdmission
          ? {}
          : { Authorization: `Bearer ${secretTemplate(secretKey)}` },
        matchedFirewall: {
          name: internalName,
          apiId: `${internalName}:0`,
          customConnectorId: connector.id,
          sourceId: connectionId,
          routingVariables: {},
        },
        forceRefresh,
        ...(intent.kind === "cloudflare_access"
          ? { networkIntent: intent }
          : {}),
        ...(networkAdmission
          ? {
              networkAdmission: true as const,
              networkRequest: {
                method: "GET",
                url:
                  connector.kind === "mcp"
                    ? connector.endpoint
                    : (connector.prefixTemplates[0] ?? ""),
                intent,
              },
            }
          : {}),
      },
      [200, 400, 403, 502],
    );
  }
  const account = await connect({ intent: "add", displayName: "First" });
  return {
    actor,
    account,
    connector,
    connectors,
    provider,
    connect,
    request,
    runId: run.runId,
    threadId: run.threadId,
    runnerGroup,
    headers,
  };
}

async function bindCustomOAuthNetwork(
  custom: Awaited<ReturnType<typeof setupCustomOAuthFirewall>>,
) {
  mocks.clerk.session(custom.actor.userId, custom.actor.orgId, "org:admin");
  const api = setupApp({ context, routes: cloudflareAccessRoutes })(
    cloudflareAccessContract,
  );
  const config = (
    await accept(
      api.create({
        headers: { authorization: "Bearer clerk-session" },
        query: { view: "scoped" },
        body: {
          id: randomUUID(),
          scope: "organization",
          name: "Refresh network",
          credentials: {
            clientId: "network-client",
            clientSecret: "network-secret",
          },
        },
      }),
      [201],
    )
  ).body;
  const connector = custom.connector;
  await custom.connectors.updateCustomConnector(custom.actor, connector.id, {
    displayName: connector.displayName,
    fields: connector.fields,
    headerInjections: connector.headerInjections,
    queryInjections: connector.queryInjections,
    storageVersion: connector.storageVersion,
    ...(connector.kind === "mcp"
      ? {
          kind: "mcp",
          authMode: "automatic",
          endpoint: connector.endpoint,
          transport: connector.transport,
        }
      : { kind: "http", prefixTemplates: connector.prefixTemplates }),
    networkBinding: { type: "cloudflare_access", configId: config.id },
  });
  return {
    api,
    config,
    intent: {
      kind: "cloudflare_access" as const,
      configId: config.id,
      generation: 1,
    },
  };
}

async function verifyAccessProtectedRefresh(
  mode: "configured" | "automatic",
  registration: "cimd" | "dcr",
  status: number,
  challenge?: string,
  oauthError?: string,
) {
  const fixture = createPublicFirewallFixture(context, {
    orgRole: "org:admin",
  });
  return await fixture.run(async () => {
    context.mocks.dns.resolve4.mockResolvedValue(["8.8.8.8"]);
    context.mocks.dns.resolve6.mockResolvedValue([]);
    let refreshCalls = 0;
    const custom = await setupCustomOAuthFirewall(
      mode,
      () => {
        refreshCalls += 1;
        if (refreshCalls > 1) {
          return HttpResponse.json({
            access_token: "explicitly-recovered",
            token_type: "Bearer",
            expires_in: 3600,
          });
        }
        const init = {
          status,
          ...(challenge ? { headers: { "www-authenticate": challenge } } : {}),
        };
        return oauthError
          ? HttpResponse.json({ error: oauthError }, init)
          : new HttpResponse("Request rejected", init);
      },
      {},
      fixture,
      { registration, protectedIssuer: true },
    );
    const connector = custom.connector;
    const { intent } = await bindCustomOAuthNetwork(custom);
    const failed = await custom.request(custom.account.id, true, false, intent);
    expect(failed).toMatchObject({
      status: 502,
      body: {
        error: {
          code: "TOKEN_REFRESH_FAILED",
          failureReason: "upstream_provider",
        },
      },
    });
    expect(refreshCalls).toBe(1);
    if ("tokenHeaders" in custom.provider) {
      expect(
        custom.provider.tokenHeaders.at(-1)?.get("CF-Access-Client-Secret"),
      ).toBe("network-secret");
    }
    const [accounts, retained] = await Promise.all([
      custom.connectors.listCustomConnectorAccounts(custom.actor, connector.id),
      custom.request(custom.account.id, false, false, intent),
    ]);
    expect(accounts).toMatchObject([
      {
        id: custom.account.id,
        connectionStatus: "connected",
        reconnectReason: null,
      },
    ]);
    expect(retained.status).toBe(200);
    expect(refreshCalls).toBe(1);
    const recovered = await custom.request(
      custom.account.id,
      true,
      false,
      intent,
    );
    expect(refreshCalls).toBe(2);
    if ("registrationBodies" in custom.provider) {
      expect(custom.provider.registrationBodies).toHaveLength(
        registration === "dcr" ? 1 : 0,
      );
    }
    expect(JSON.stringify(failed.body)).not.toContain("network-secret");
    return recovered;
  });
}

test(
  "webhooks-agent-firewall-auth-custom-oauth-005 preserves configured OAuth when Access rejects the refresh with 401",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyAccessProtectedRefresh("configured", "cimd", 401),
    ).resolves.toMatchObject({
      status: 200,
      body: { headers: { Authorization: "Bearer explicitly-recovered" } },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-009 treats an Access-protected invalid_grant as upstream failure",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyAccessProtectedRefresh(
        "configured",
        "cimd",
        400,
        undefined,
        "invalid_grant",
      ),
    ).resolves.toMatchObject({
      status: 200,
      body: { headers: { Authorization: "Bearer explicitly-recovered" } },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-011 retains configured OAuth after an Access-protected Basic challenge",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyAccessProtectedRefresh(
        "configured",
        "cimd",
        401,
        "Basic",
        "invalid_client",
      ),
    ).resolves.toMatchObject({
      status: 200,
      body: { headers: { Authorization: "Bearer explicitly-recovered" } },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-021 preserves DCR automatic OAuth when Access rejects the refresh with 401",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyAccessProtectedRefresh("automatic", "dcr", 401),
    ).resolves.toMatchObject({
      status: 200,
      body: { headers: { Authorization: "Bearer explicitly-recovered" } },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-027 preserves DCR automatic OAuth after an Access-protected Basic invalid_client rejection",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyAccessProtectedRefresh(
        "automatic",
        "dcr",
        401,
        "Basic",
        "invalid_client",
      ),
    ).resolves.toMatchObject({
      status: 200,
      body: { headers: { Authorization: "Bearer explicitly-recovered" } },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-029 opts into network admission without changing legacy refresh responses",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = createPublicFirewallFixture(context, {
      orgRole: "org:admin",
    });
    await fixture.run(async () => {
      const custom = await setupCustomOAuthFirewall(
        "configured",
        undefined,
        {},
        fixture,
      );
      const legacy = await custom.request(custom.account.id, false);
      expect(legacy.status).toBe(200);
      expect(legacy.body).not.toHaveProperty("networkAdmission");

      const admitted = await custom.request(custom.account.id, false, true);
      expect(admitted.status).toBe(200);
      expect(admitted.body).toMatchObject({
        expiresAt: null,
        networkAdmission: { kind: "direct" },
      });
    });
  },
);

async function verifyUpstreamRecovery(
  mode: "configured" | "automatic",
  status: number,
  error: string,
) {
  const publicFixture = createPublicFirewallFixture(context, {
    orgRole: "org:admin",
  });
  return await publicFixture.run(async () => {
    const custom = await setupCustomOAuthFirewall(
      mode,
      (attempt) => {
        return attempt <= 2
          ? HttpResponse.json({ error }, { status })
          : HttpResponse.json({
              access_token: "custom-recovered",
              token_type: "Bearer",
              expires_in: 3600,
            });
      },
      {},
      publicFixture,
    );
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const failed = await custom.request(custom.account.id, true);
      expect(failed.status).toBe(502);
      expect(failed.body).toMatchObject({
        error: {
          code: "TOKEN_REFRESH_FAILED",
          failureReason: "upstream_provider",
        },
      });
    }
    expect(custom.provider.tokenBodies).toHaveLength(3);
    await expect(
      custom.connectors.listCustomConnectorAccounts(
        custom.actor,
        custom.connector.id,
      ),
    ).resolves.toContainEqual(
      expect.objectContaining({
        id: custom.account.id,
        connectionStatus: "connected",
        reconnectReason: null,
      }),
    );
    const recovered = await custom.request(custom.account.id, true);
    return recovered;
  });
}

test(
  "webhooks-agent-firewall-auth-custom-oauth-035 keeps a configured account connected through a provider outage",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyUpstreamRecovery("configured", 503, "server_error"),
    ).resolves.toMatchObject({
      status: 200,
      body: { headers: { Authorization: "Bearer custom-recovered" } },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-036 keeps a configured account connected through provider rate limiting",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyUpstreamRecovery("configured", 429, "temporarily_unavailable"),
    ).resolves.toMatchObject({
      status: 200,
      body: { headers: { Authorization: "Bearer custom-recovered" } },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-039 keeps a CIMD account connected through a provider outage",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyUpstreamRecovery("automatic", 503, "server_error"),
    ).resolves.toMatchObject({
      status: 200,
      body: { headers: { Authorization: "Bearer custom-recovered" } },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-040 keeps a CIMD account connected through provider rate limiting",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyUpstreamRecovery("automatic", 429, "temporarily_unavailable"),
    ).resolves.toMatchObject({
      status: 200,
      body: { headers: { Authorization: "Bearer custom-recovered" } },
    });
  },
);

async function verifyNewRefreshIdentity(mode: "configured" | "automatic") {
  const publicFixture = createPublicFirewallFixture(context, {
    orgRole: "org:admin",
  });
  return await publicFixture.run(async () => {
    const custom = await setupCustomOAuthFirewall(
      mode,
      undefined,
      {
        refresh: {
          subject: `${mode}-refresh-user`,
          userInfoUsername: `${mode}-refresh-name`,
          userInfoEmail: `${mode}-refresh@example.test`,
        },
      },
      publicFixture,
    );

    const refreshed = await custom.request(custom.account.id, true);
    await expect(
      custom.connectors.listCustomConnectorAccounts(
        custom.actor,
        custom.connector.id,
      ),
    ).resolves.toContainEqual(
      expect.objectContaining({
        id: custom.account.id,
        externalId: `${mode}-refresh-user`,
        externalUsername: `${mode}-refresh-name`,
        externalEmail: `${mode}-refresh@example.test`,
        connectionStatus: "connected",
        reconnectReason: null,
      }),
    );
    return refreshed;
  });
}

test(
  "webhooks-agent-firewall-auth-custom-oauth-041 populates an unnamed configured account from verified refresh identity",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(verifyNewRefreshIdentity("configured")).resolves.toMatchObject(
      {
        status: 200,
        body: {
          headers: {
            Authorization: "Bearer custom-oauth-refreshed-access-token",
          },
        },
      },
    );
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-043 populates an unnamed CIMD account from verified refresh identity",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(verifyNewRefreshIdentity("automatic")).resolves.toMatchObject({
      status: 200,
      body: {
        headers: { Authorization: "Bearer automatic-refreshed-access-token" },
      },
    });
  },
);

async function verifyChangedRefreshIdentity(mode: "configured" | "automatic") {
  const publicFixture = createPublicFirewallFixture(context, {
    orgRole: "org:admin",
  });
  return await publicFixture.run(async () => {
    const custom = await setupCustomOAuthFirewall(
      mode,
      undefined,
      {
        initial: {
          subject: `${mode}-original-user`,
          userInfoUsername: `${mode}-original-name`,
          userInfoEmail: `${mode}-original@example.test`,
        },
        refresh: {
          subject: `${mode}-other-user`,
          userInfoUsername: `${mode}-other-name`,
          userInfoEmail: `${mode}-other@example.test`,
        },
      },
      publicFixture,
    );

    const refreshed = await custom.request(custom.account.id, true);
    await expect(
      custom.connectors.listCustomConnectorAccounts(
        custom.actor,
        custom.connector.id,
      ),
    ).resolves.toContainEqual(
      expect.objectContaining({
        id: custom.account.id,
        externalId: `${mode}-other-user`,
        externalUsername: `${mode}-other-name`,
        externalEmail: `${mode}-other@example.test`,
        connectionStatus: "connected",
        reconnectReason: null,
      }),
    );
    return refreshed;
  });
}

test(
  "webhooks-agent-firewall-auth-custom-oauth-042 updates configured OAuth account metadata after verified identity changes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyChangedRefreshIdentity("configured"),
    ).resolves.toMatchObject({
      status: 200,
      body: {
        headers: {
          Authorization: "Bearer custom-oauth-refreshed-access-token",
        },
      },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-044 updates CIMD account metadata after verified identity changes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyChangedRefreshIdentity("automatic"),
    ).resolves.toMatchObject({
      status: 200,
      body: {
        headers: { Authorization: "Bearer automatic-refreshed-access-token" },
      },
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-045 preserves the configured account identity when refresh verification fails",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const publicFixture = createPublicFirewallFixture(context, {
      orgRole: "org:admin",
    });
    await publicFixture.run(async () => {
      const custom = await setupCustomOAuthFirewall(
        "configured",
        undefined,
        {
          initial: {
            subject: "static-preserved-user",
            userInfoUsername: "static-preserved-name",
            userInfoEmail: "static-preserved@example.test",
          },
          refresh: {
            subject: "static-untrusted-user",
            invalidIdToken: true,
          },
        },
        publicFixture,
      );

      const refreshed = await custom.request(custom.account.id, true);
      expect(refreshed.status).toBe(200);
      expect(refreshed.body).toMatchObject({
        headers: {
          Authorization: "Bearer custom-oauth-refreshed-access-token",
        },
      });
      await expect(
        custom.connectors.listCustomConnectorAccounts(
          custom.actor,
          custom.connector.id,
        ),
      ).resolves.toContainEqual(
        expect.objectContaining({
          id: custom.account.id,
          externalId: "static-preserved-user",
          externalUsername: "static-preserved-name",
          externalEmail: "static-preserved@example.test",
          connectionStatus: "connected",
          reconnectReason: null,
        }),
      );
    });
  },
);

test(
  "mcp-oauth-foundations-027 rejects a redirected token refresh without replaying it",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = createPublicFirewallFixture(context, {
      orgRole: "org:admin",
    });
    await fixture.run(async () => {
      const redirectTarget = `https://${randomUUID()}.example.test/other-token`;
      const redirected: string[] = [];
      server.use(
        http.post(redirectTarget, ({ request }) => {
          redirected.push(request.url);
          return HttpResponse.json({ access_token: "replayed" });
        }),
      );
      const custom = await setupCustomOAuthFirewall(
        "configured",
        () => {
          return new HttpResponse(null, {
            status: 307,
            headers: { location: redirectTarget },
          });
        },
        {},
        fixture,
        {
          configuredClient: {
            clientId: "redirect-client",
            clientSecret: "redirect-secret",
            tokenEndpointAuthMethod: "client_secret_basic",
            refreshToken: "secret",
          },
        },
      );
      const provider = custom.provider;
      if (!("authorizationHeaders" in provider)) {
        throw new Error("Expected the configured OAuth provider");
      }
      const refreshesBefore = provider.tokenBodies.length;

      const refused = await custom.request(custom.account.id, true);

      expect(refused).toMatchObject({
        status: 502,
        body: {
          error: {
            code: "TOKEN_REFRESH_FAILED",
            message: expect.stringContaining(custom.connector.id),
            connectors: [custom.connector.id],
            failureReason: "upstream_provider",
          },
        },
      });
      const refreshes = provider.tokenBodies.slice(refreshesBefore);
      expect(
        refreshes.map((body) => {
          return body.toString();
        }),
      ).toStrictEqual(["grant_type=refresh_token&refresh_token=secret"]);
      expect(provider.authorizationHeaders.at(-1)).toBe(
        `Basic ${Buffer.from("redirect-client:redirect-secret").toString("base64")}`,
      );
      expect(redirected).toStrictEqual([]);
    });
  },
);
