import { Buffer } from "node:buffer";
import { randomUUID } from "node:crypto";
import { cloudflareAccessContract } from "@okouai/api-contracts/contracts/cloudflare-access";
import { HttpResponse, http } from "msw";
import { describe, expect, it, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { cloudflareAccessRoutes } from "../cloudflare-access";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockAutomaticMcpOAuthProvider,
  mockCustomConnectorOAuth2Provider,
  mockOAuthProviderDns,
  type OAuthIdentityFixtureOptions,
} from "./helpers/api-bdd-connectors";
import { createFirewallApi } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createPublicFirewallFixture,
  type PublicFirewallFixture,
} from "./helpers/public-firewall-fixture";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);

// The configured provider serves its API and token endpoint from one host, so
// an Access binding on the connector also covers its refresh requests.
const API_BASE = "https://custom-oauth.example.test/";
const PUBLIC_API_ORIGIN = "https://api.okou.ai";

type Refresh = (attempt: number) => Response | Promise<Response>;

interface AccessCredentials {
  readonly configId: string;
  readonly clientId: string;
  readonly clientSecret: string;
}

function tokenJson(accessToken: string): Response {
  return HttpResponse.json({
    access_token: accessToken,
    token_type: "Bearer",
    expires_in: 3600,
  });
}

function oauthError(
  status: number,
  error: string,
  challenge?: string,
): Response {
  return HttpResponse.json(
    { error },
    challenge
      ? { status, headers: { "www-authenticate": challenge } }
      : { status },
  );
}

function plainRejection(status: number, challenge?: string): Response {
  return new HttpResponse("gateway rejected the request", {
    status,
    headers: {
      "content-type": "text/plain",
      ...(challenge ? { "www-authenticate": challenge } : {}),
    },
  });
}

/** Rejects the first `failures` refreshes, then issues `recovered`. */
function failThenIssue(
  failures: number,
  failure: () => Response,
  recovered: string,
): Refresh {
  return (attempt) => {
    return attempt <= failures ? failure() : tokenJson(recovered);
  };
}

async function ownedOrganization(): Promise<PublicFirewallFixture> {
  const fixture = createPublicFirewallFixture(context);
  createFirewallApi(context).seedClerkDirectory(fixture.actor);
  await fixture.run(() => {
    return createBddApi(context).bootstrapLimitedFreeOnboarding(fixture.actor);
  });
  return fixture;
}

async function organizationAccess(
  fixture: PublicFirewallFixture,
): Promise<AccessCredentials> {
  const { actor } = fixture;
  const credentials = {
    configId: randomUUID(),
    clientId: `issuer-${randomUUID()}.access`,
    clientSecret: `access-secret-${randomUUID()}`,
  };
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  await accept(
    setupApp({ context, routes: cloudflareAccessRoutes })(
      cloudflareAccessContract,
    ).create({
      headers: { authorization: "Bearer clerk-session" },
      query: {},
      body: {
        id: credentials.configId,
        name: "Issuer service token",
        scope: "organization",
        credentials: {
          clientId: credentials.clientId,
          clientSecret: credentials.clientSecret,
        },
      },
    }),
    [201],
  );
  return credentials;
}

function accessBinding(access: AccessCredentials | undefined) {
  return access
    ? {
        networkBinding: {
          type: "cloudflare_access" as const,
          configId: access.configId,
        },
      }
    : {};
}

/**
 * Automatic MCP OAuth publishes its client metadata from the public API
 * origin, so the discovered flow starts and completes there.
 */
async function authorizeAccount(
  fixture: PublicFirewallFixture,
  connectorId: string,
  automaticIssuer?: string,
): Promise<void> {
  const connectors = createConnectorBddApi(context);
  const origin = automaticIssuer ? { baseUrl: PUBLIC_API_ORIGIN } : {};
  const authorizationUrl = automaticIssuer
    ? await connectors.startCustomConnectorOAuth2AtBaseUrl(
        fixture.actor,
        connectorId,
        PUBLIC_API_ORIGIN,
      )
    : await connectors.startCustomConnectorOAuth2(fixture.actor, connectorId);
  const state = new URL(authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected the authorization request to carry state");
  }
  const completed =
    await connectors.completeCustomConnectorOAuth2CallbackResult(
      {
        code: `grant-${randomUUID()}`,
        state,
        ...(automaticIssuer ? { iss: automaticIssuer } : {}),
      },
      origin,
    );
  expect(completed.body.status).toBe("success");
}

/** A records API whose Bearer token comes from the member's own OAuth grant. */
async function connectConfiguredApi(
  fixture: PublicFirewallFixture,
  options: {
    readonly clientId?: string;
    readonly clientSecret?: string;
    readonly tokenEndpointAuthMethod?:
      "client_secret_basic" | "client_secret_post";
    readonly refreshToken?: string;
    readonly refresh?: Refresh;
    readonly identity?: OAuthIdentityFixtureOptions;
    readonly refreshIdentity?: OAuthIdentityFixtureOptions;
    readonly access?: AccessCredentials;
  } = {},
) {
  mockOAuthProviderDns(context, [API_BASE]);
  const provider = mockCustomConnectorOAuth2Provider(context, {
    initialExpiresIn: 3600,
    ...(options.refreshToken
      ? { initialRefreshToken: options.refreshToken }
      : {}),
    ...(options.refresh ? { refreshResponse: options.refresh } : {}),
    ...(options.identity ? { identity: options.identity } : {}),
    ...(options.refreshIdentity
      ? { refreshIdentity: options.refreshIdentity }
      : {}),
  });
  const connector = await createConnectorBddApi(context).createCustomConnector(
    fixture.actor,
    {
      displayName: `Records ${randomUUID().slice(0, 8)}`,
      prefixTemplates: [API_BASE],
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
        clientId: options.clientId ?? "branded-oauth-client-id",
        clientSecret: options.clientSecret ?? "branded-oauth-client-secret",
        authorizationUrl: provider.authorizationUrl,
        tokenUrl: provider.tokenUrl,
        tokenEndpointAuthMethod:
          options.tokenEndpointAuthMethod ?? "client_secret_post",
        pkceMethod: "S256",
        scopes: ["records.read"],
        authorizationParams: {},
      },
      ...accessBinding(options.access),
    },
  );
  fixture.registerCustomConnector(connector.id);
  await authorizeAccount(fixture, connector.id);
  const refreshes = () => {
    return provider.tokenBodies.filter((body) => {
      return body.get("grant_type") === "refresh_token";
    });
  };
  return { connector, provider, refreshes };
}

/** An MCP server whose OAuth client the API discovers and registers itself. */
async function connectAutomaticMcp(
  fixture: PublicFirewallFixture,
  options: {
    readonly registration: "cimd" | "dcr";
    readonly refresh?: Refresh;
    readonly identity?: OAuthIdentityFixtureOptions;
    readonly refreshIdentity?: OAuthIdentityFixtureOptions;
    readonly access?: AccessCredentials;
  },
) {
  // Hosted CIMD clients publish metadata from the production API sibling.
  mockEnv("APP_URL", "https://app.okou.ai");
  const origin = `https://mcp-${randomUUID().slice(0, 8)}.example.test`;
  const provider = mockAutomaticMcpOAuthProvider(context, {
    registration: options.registration,
    // Serving MCP from the host root puts the co-hosted issuer under the
    // connector's Access-protected firewall base.
    endpoint: `${origin}/`,
    issuer: origin,
    initialExpiresIn: 3600,
    ...(options.refresh ? { refreshResponse: options.refresh } : {}),
    ...(options.identity ? { identity: options.identity } : {}),
    ...(options.refreshIdentity
      ? { refreshIdentity: options.refreshIdentity }
      : {}),
  });
  const connector = await createConnectorBddApi(context).createCustomConnector(
    fixture.actor,
    {
      kind: "mcp",
      displayName: `Workspace MCP ${randomUUID().slice(0, 8)}`,
      endpoint: provider.endpoint,
      transport: "streamable-http",
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
      ...accessBinding(options.access),
    },
  );
  fixture.registerCustomConnector(connector.id);
  await authorizeAccount(fixture, connector.id, provider.issuer);
  const refreshCount = () => {
    return provider.tokenBodies.filter((body) => {
      return body.get("grant_type") === "refresh_token";
    }).length;
  };
  return { connector, provider, refreshCount };
}

/** Dispatches a chat Run and plays its Runner firewall for one connector. */
async function connectorRun(
  fixture: PublicFirewallFixture,
  connectorId: string,
) {
  const runs = createRunsApi(context);
  createBddApi(context).acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const group = await runs.configureRunnerGroup();
  await createChatFilesBddApi(context).requestSendEvent(
    fixture.actor,
    {
      prompt: "Read today's records through the workspace connector",
      clientEventId: randomUUID(),
      model: null,
    },
    [201],
  );
  const execution = await runs.nextReceivedExecution(group);
  fixture.registerExecution(execution.runId, execution.sandboxToken);

  const entry = execution.firewalls?.find((candidate) => {
    return (
      candidate.kind === "inline" && candidate.customConnectorId === connectorId
    );
  });
  if (entry?.kind !== "inline") {
    throw new Error("Expected the Run to carry the connector firewall");
  }
  const [api] = entry.firewall.apis;
  if (!api?.id) {
    throw new Error("Expected the connector firewall to expose an API");
  }
  const headers = { authorization: `Bearer ${execution.firewallToken}` };
  const shared = {
    ...(execution.secretConnectorMap
      ? { secretConnectorMap: execution.secretConnectorMap }
      : {}),
    ...(execution.secretConnectorMetadataMap
      ? { secretConnectorMetadataMap: execution.secretConnectorMetadataMap }
      : {}),
    ...(execution.vars ? { vars: execution.vars } : {}),
    matchedFirewall: {
      name: entry.firewall.name,
      apiId: api.id,
      customConnectorId: connectorId,
      ...(entry.sourceId ? { sourceId: entry.sourceId } : {}),
      routingVariables: {},
    },
  };
  const firewall = createFirewallApi(context);
  return {
    async authorize(forceRefresh: boolean) {
      return await firewall.requestFirewallAuth(
        headers,
        {
          ...shared,
          authHeaders: api.auth.headers ?? {},
          ...(api.networkIntent ? { networkIntent: api.networkIntent } : {}),
          ...(forceRefresh ? { forceRefresh: true } : {}),
        },
        [200, 502],
      );
    },
    async admitDirect() {
      return await firewall.requestFirewallAuth(
        headers,
        {
          ...shared,
          authHeaders: {},
          networkAdmission: true,
          networkRequest: {
            method: "GET",
            url: `${API_BASE}records`,
            intent: { kind: "direct" },
          },
        },
        [200],
      );
    },
  };
}

async function accountOf(fixture: PublicFirewallFixture, connectorId: string) {
  const accounts = await createConnectorBddApi(
    context,
  ).listCustomConnectorAccounts(fixture.actor, connectorId);
  expect(accounts).toHaveLength(1);
  return accounts[0];
}

function expectUpstreamRefreshFailure(
  response: { readonly status: number; readonly body: unknown },
  secret?: string,
): void {
  expect(response.status).toBe(502);
  expect(response.body).toMatchObject({
    error: { code: "TOKEN_REFRESH_FAILED", failureReason: "upstream_provider" },
  });
  if (secret) {
    expect(JSON.stringify(response.body)).not.toContain(secret);
  }
}

/** Returns the forced retry that follows the rejected refresh. */
async function configuredAccessRecovery(failure: () => Response) {
  const fixture = await ownedOrganization();
  return await fixture.run(async () => {
    const access = await organizationAccess(fixture);
    const { connector, refreshes } = await connectConfiguredApi(fixture, {
      access,
      refresh: failThenIssue(1, failure, "explicitly-recovered"),
    });
    const run = await connectorRun(fixture, connector.id);

    expectUpstreamRefreshFailure(
      await run.authorize(true),
      access.clientSecret,
    );
    await expect(accountOf(fixture, connector.id)).resolves.toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });

    expect((await run.authorize(false)).status).toBe(200);
    expect(refreshes()).toHaveLength(1);

    const recovered = await run.authorize(true);
    expect(refreshes()).toHaveLength(2);
    return recovered;
  });
}

/** Returns the forced retry that follows the rejected refresh. */
async function dcrAccessRecovery(failure: () => Response) {
  const fixture = await ownedOrganization();
  return await fixture.run(async () => {
    const access = await organizationAccess(fixture);
    const { connector, provider, refreshCount } = await connectAutomaticMcp(
      fixture,
      {
        registration: "dcr",
        access,
        refresh: failThenIssue(1, failure, "explicitly-recovered"),
      },
    );
    const run = await connectorRun(fixture, connector.id);

    expectUpstreamRefreshFailure(
      await run.authorize(true),
      access.clientSecret,
    );
    await expect(accountOf(fixture, connector.id)).resolves.toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });
    const failedRefresh = provider.tokenBodies.findIndex((body) => {
      return body.get("grant_type") === "refresh_token";
    });
    expect(
      provider.tokenHeaders[failedRefresh]?.get("cf-access-client-secret"),
    ).toBe(access.clientSecret);

    expect((await run.authorize(false)).status).toBe(200);
    expect(refreshCount()).toBe(1);

    const recovered = await run.authorize(true);
    expect(refreshCount()).toBe(2);
    expect(provider.registrationBodies).toHaveLength(1);
    return recovered;
  });
}

function authorizedWith(token: string) {
  return {
    status: 200,
    body: { headers: { Authorization: `Bearer ${token}` } },
  };
}

function plainUnauthorized(): Response {
  return plainRejection(401);
}

function invalidGrant(): Response {
  return oauthError(400, "invalid_grant");
}

function basicInvalidClient(): Response {
  return oauthError(401, "invalid_client", "Basic");
}

describe("Access-protected refresh keeps the account through an unattributed rejection", () => {
  it(
    "webhooks-agent-firewall-auth-custom-oauth-005 configured OAuth behind the issuer's Access token recovers from a plain 401 without a challenge",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        configuredAccessRecovery(plainUnauthorized),
      ).resolves.toMatchObject(authorizedWith("explicitly-recovered"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-009 configured OAuth behind the issuer's Access token recovers from a 400 invalid_grant",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        configuredAccessRecovery(invalidGrant),
      ).resolves.toMatchObject(authorizedWith("explicitly-recovered"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-011 configured OAuth behind the issuer's Access token recovers from a 401 Basic invalid_client",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        configuredAccessRecovery(basicInvalidClient),
      ).resolves.toMatchObject(authorizedWith("explicitly-recovered"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-021 a DCR-registered MCP server behind the issuer's Access token recovers from a plain 401 without a challenge",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(dcrAccessRecovery(plainUnauthorized)).resolves.toMatchObject(
        authorizedWith("explicitly-recovered"),
      );
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-027 a DCR-registered MCP server behind the issuer's Access token recovers from a 401 Basic invalid_client",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        dcrAccessRecovery(basicInvalidClient),
      ).resolves.toMatchObject(authorizedWith("explicitly-recovered"));
    },
  );
});

function providerOutage(): Response {
  return oauthError(503, "server_error");
}

function rateLimit(): Response {
  return oauthError(429, "temporarily_unavailable");
}

/** Returns the third forced request, after two quiet refresh failures. */
async function quietRecovery(
  kind: "configured" | "cimd",
  failure: () => Response,
) {
  const fixture = await ownedOrganization();
  return await fixture.run(async () => {
    const refresh = failThenIssue(2, failure, "custom-recovered");
    const { connector, provider } =
      kind === "configured"
        ? await connectConfiguredApi(fixture, { refresh })
        : await connectAutomaticMcp(fixture, { registration: "cimd", refresh });
    const run = await connectorRun(fixture, connector.id);

    expectUpstreamRefreshFailure(await run.authorize(true));
    expectUpstreamRefreshFailure(await run.authorize(true));
    expect(provider.tokenBodies).toHaveLength(3);
    await expect(accountOf(fixture, connector.id)).resolves.toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });

    return await run.authorize(true);
  });
}

describe("quiet refresh failures stay observable and recoverable", () => {
  it(
    "webhooks-agent-firewall-auth-custom-oauth-035 configured OAuth reports two provider outage refreshes and recovers on the third",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        quietRecovery("configured", providerOutage),
      ).resolves.toMatchObject(authorizedWith("custom-recovered"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-036 configured OAuth reports two rate limit refreshes and recovers on the third",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        quietRecovery("configured", rateLimit),
      ).resolves.toMatchObject(authorizedWith("custom-recovered"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-039 a CIMD MCP server reports two provider outage refreshes and recovers on the third",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        quietRecovery("cimd", providerOutage),
      ).resolves.toMatchObject(authorizedWith("custom-recovered"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-040 a CIMD MCP server reports two rate limit refreshes and recovers on the third",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(quietRecovery("cimd", rateLimit)).resolves.toMatchObject(
        authorizedWith("custom-recovered"),
      );
    },
  );
});

function identity(prefix: string): OAuthIdentityFixtureOptions {
  return {
    subject: `${prefix}-user`,
    tokenUsername: `${prefix}-name`,
    tokenEmail: `${prefix}@example.test`,
  };
}

function connectedAs(prefix: string) {
  return {
    externalId: `${prefix}-user`,
    externalUsername: `${prefix}-name`,
    externalEmail: `${prefix}@example.test`,
    connectionStatus: "connected",
    reconnectReason: null,
  };
}

/** Returns the account as listed after one forced identity refresh. */
async function configuredIdentityRefresh(
  initial: string | undefined,
  refreshed: string,
) {
  const fixture = await ownedOrganization();
  return await fixture.run(async () => {
    const { connector } = await connectConfiguredApi(fixture, {
      ...(initial ? { identity: identity(initial) } : {}),
      refreshIdentity: identity(refreshed),
    });
    const run = await connectorRun(fixture, connector.id);

    expect((await run.authorize(true)).body).toMatchObject({
      headers: { Authorization: "Bearer custom-oauth-refreshed-access-token" },
    });
    return await accountOf(fixture, connector.id);
  });
}

/** Returns the account as listed after one forced identity refresh. */
async function cimdIdentityRefresh(
  initial: string | undefined,
  refreshed: string,
) {
  const fixture = await ownedOrganization();
  return await fixture.run(async () => {
    const { connector } = await connectAutomaticMcp(fixture, {
      registration: "cimd",
      ...(initial ? { identity: identity(initial) } : {}),
      refreshIdentity: identity(refreshed),
    });
    const run = await connectorRun(fixture, connector.id);

    expect((await run.authorize(true)).body).toMatchObject({
      headers: { Authorization: "Bearer automatic-refreshed-access-token" },
    });
    return await accountOf(fixture, connector.id);
  });
}

describe("verified refresh identity updates the account without a reconnect", () => {
  it(
    "webhooks-agent-firewall-auth-custom-oauth-041 configured OAuth refresh names a previously unnamed account",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        configuredIdentityRefresh(undefined, "configured-refresh"),
      ).resolves.toMatchObject(connectedAs("configured-refresh"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-042 configured OAuth refresh moves the account to the newly verified principal",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        configuredIdentityRefresh("configured-original", "configured-other"),
      ).resolves.toMatchObject(connectedAs("configured-other"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-043 CIMD MCP refresh names a previously unnamed account",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        cimdIdentityRefresh(undefined, "automatic-refresh"),
      ).resolves.toMatchObject(connectedAs("automatic-refresh"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-044 CIMD MCP refresh moves the account to the newly verified principal",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        cimdIdentityRefresh("automatic-original", "automatic-other"),
      ).resolves.toMatchObject(connectedAs("automatic-other"));
    },
  );

  it(
    "webhooks-agent-firewall-auth-custom-oauth-045 keeps the connected identity when the refreshed ID token cannot be verified",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = await ownedOrganization();
      await fixture.run(async () => {
        const { connector } = await connectConfiguredApi(fixture, {
          identity: identity("static-preserved"),
          refreshIdentity: {
            subject: "static-untrusted-user",
            invalidIdToken: true,
          },
        });
        const run = await connectorRun(fixture, connector.id);

        expect((await run.authorize(true)).body).toMatchObject({
          headers: {
            Authorization: "Bearer custom-oauth-refreshed-access-token",
          },
        });
        await expect(accountOf(fixture, connector.id)).resolves.toMatchObject(
          connectedAs("static-preserved"),
        );
      });
    },
  );
});

test(
  "webhooks-agent-firewall-auth-custom-oauth-029 answers network admission only when the Runner asks for it",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = await ownedOrganization();
    await fixture.run(async () => {
      const { connector } = await connectConfiguredApi(fixture);
      const run = await connectorRun(fixture, connector.id);

      const installed = await run.authorize(false);
      expect(installed.status).toBe(200);
      expect(installed.body).not.toHaveProperty("networkAdmission");
      expect((await run.authorize(false)).body).toStrictEqual(installed.body);

      const admitted = await run.admitDirect();
      expect(admitted.body).toMatchObject({
        expiresAt: null,
        networkAdmission: { kind: "direct" },
      });
    });
  },
);

test(
  "mcp-oauth-foundations-027 fails a redirected refresh without replaying it to the redirect target",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = await ownedOrganization();
    await fixture.run(async () => {
      let redirectTargetCalls = 0;
      const redirectTarget = "https://custom-oauth.example.test/token/moved";
      server.use(
        http.post(redirectTarget, () => {
          redirectTargetCalls += 1;
          return tokenJson("replayed-access-token");
        }),
      );
      const { connector, provider, refreshes } = await connectConfiguredApi(
        fixture,
        {
          clientId: "redirect-client",
          clientSecret: "redirect-client-secret",
          tokenEndpointAuthMethod: "client_secret_basic",
          refreshToken: "secret",
          refresh: () => {
            return new HttpResponse(null, {
              status: 307,
              headers: { location: redirectTarget },
            });
          },
        },
      );
      const run = await connectorRun(fixture, connector.id);

      const failed = await run.authorize(true);
      expectUpstreamRefreshFailure(failed);
      expect(failed.body).toMatchObject({
        error: {
          message: expect.stringContaining(connector.id),
          connectors: [connector.id],
        },
      });
      expect(refreshes().map(String)).toStrictEqual([
        "grant_type=refresh_token&refresh_token=secret",
      ]);
      expect(provider.authorizationHeaders.at(-1)).toBe(
        `Basic ${Buffer.from("redirect-client:redirect-client-secret").toString("base64")}`,
      );
      expect(redirectTargetCalls).toBe(0);
    });
  },
);
