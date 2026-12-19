import { Buffer } from "node:buffer";
import { randomUUID } from "node:crypto";
import { runWebhookContract } from "@okouai/api-contracts/contracts/webhooks";
import { HttpResponse, http } from "msw";
import { describe, expect, it, test } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { setupRawAppRequest } from "../../../__tests__/test-helpers";

import {
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import { webhooksAgentFirewallAuthRoutes } from "../webhooks-agent-firewall-auth";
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
createRouteMocks(context);

const API_BASE = "https://custom-oauth.example.test/";
const PUBLIC_API_ORIGIN = "https://api.okou.ai";

type Refresh = (attempt: number) => Response | Promise<Response>;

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
      "none" | "client_secret_basic" | "client_secret_post";
    readonly authorizationParams?: Readonly<Record<string, string>>;
    readonly refreshToken?: string | null;
    readonly rotatedRefreshToken?: string;
    readonly refresh?: Refresh;
    readonly identity?: OAuthIdentityFixtureOptions;
    readonly refreshIdentity?: OAuthIdentityFixtureOptions;
  } = {},
) {
  mockOAuthProviderDns(context, [API_BASE]);
  const provider = mockCustomConnectorOAuth2Provider(context, {
    initialExpiresIn: 3600,
    ...(options.refreshToken !== undefined
      ? { initialRefreshToken: options.refreshToken }
      : {}),
    ...(options.rotatedRefreshToken
      ? { rotatedRefreshToken: options.rotatedRefreshToken }
      : {}),
    ...(options.refresh ? { refreshResponse: options.refresh } : {}),
    ...(options.identity ? { identity: options.identity } : {}),
    ...(options.refreshIdentity
      ? { refreshIdentity: options.refreshIdentity }
      : {}),
  });
  const tokenEndpointAuthMethod =
    options.tokenEndpointAuthMethod ?? "client_secret_post";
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
        ...(tokenEndpointAuthMethod === "none"
          ? {}
          : {
              clientSecret:
                options.clientSecret ?? "branded-oauth-client-secret",
            }),
        authorizationUrl: provider.authorizationUrl,
        tokenUrl: provider.tokenUrl,
        tokenEndpointAuthMethod,
        pkceMethod: "S256",
        scopes: ["records.read"],
        authorizationParams: { ...options.authorizationParams },
      },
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
  },
) {
  // Hosted CIMD clients publish metadata from the production API sibling.
  mockEnv("APP_URL", "https://app.okou.ai");
  const origin = `https://mcp-${randomUUID().slice(0, 8)}.example.test`;
  const provider = mockAutomaticMcpOAuthProvider(context, {
    registration: options.registration,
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
    async requestUnsupportedIntent(phase: "credentials" | "admission") {
      const intent = { kind: "unsupported" };
      const request = setupRawAppRequest({
        context,
        routes: webhooksAgentFirewallAuthRoutes,
      });
      return await request(runWebhookContract.firewallAuth.path, {
        method: "POST",
        headers: { ...headers, "content-type": "application/json" },
        body: JSON.stringify(
          phase === "credentials"
            ? {
                ...shared,
                authHeaders: api.auth.headers ?? {},
                networkIntent: intent,
              }
            : {
                ...shared,
                authHeaders: {},
                networkAdmission: true,
                networkRequest: {
                  method: "GET",
                  url: `${API_BASE}records`,
                  intent,
                },
              },
        ),
      });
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

function expectUpstreamRefreshFailure(response: {
  readonly status: number;
  readonly body: unknown;
}): void {
  expect(response.status).toBe(502);
  expect(response.body).toMatchObject({
    error: { code: "TOKEN_REFRESH_FAILED", failureReason: "upstream_provider" },
  });
}

function authorizedWith(token: string) {
  return {
    status: 200,
    body: { headers: { Authorization: `Bearer ${token}` } },
  };
}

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

      for (const phase of ["credentials", "admission"] as const) {
        const denied = await run.requestUnsupportedIntent(phase);
        expect(denied.status).toBe(400);
        expect(denied.body).toMatchObject({ error: { code: "BAD_REQUEST" } });
      }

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

test(
  "webhooks-agent-firewall-auth-custom-oauth-037 forwards RFC 8707 resource on static OAuth refresh for public PKCE clients",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = await ownedOrganization();
    await fixture.run(async () => {
      const resource = "https://custom-oauth.example.test/";
      const { connector, provider, refreshes } = await connectConfiguredApi(
        fixture,
        {
          clientId: "public-refresh-client",
          tokenEndpointAuthMethod: "none",
          authorizationParams: { resource, prompt: "consent" },
          refreshToken: "public-refresh-token",
        },
      );
      const run = await connectorRun(fixture, connector.id);

      const refreshed = await run.authorize(true);
      expect(refreshed).toMatchObject(
        authorizedWith("custom-oauth-refreshed-access-token"),
      );
      expect(provider.authorizationHeaders.at(-1)).toBeNull();
      const refreshForm = refreshes().at(-1);
      expect(refreshForm?.get("client_id")).toBe("public-refresh-client");
      expect(refreshForm?.get("client_secret")).toBeNull();
      expect(refreshForm?.get("refresh_token")).toBe("public-refresh-token");
      expect(refreshForm?.get("resource")).toBe(resource);
      expect(refreshForm?.get("prompt")).toBeNull();
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-038 forceRefresh does not poison a non-expired custom OAuth account without a refresh token",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = await ownedOrganization();
    await fixture.run(async () => {
      const { connector, refreshes } = await connectConfiguredApi(fixture, {
        refreshToken: null,
      });
      const run = await connectorRun(fixture, connector.id);

      const forced = await run.authorize(true);
      expect(forced).toMatchObject(
        authorizedWith("custom-oauth-initial-access-token"),
      );
      expect(refreshes()).toHaveLength(0);
      await expect(accountOf(fixture, connector.id)).resolves.toMatchObject({
        connectionStatus: "connected",
        reconnectReason: null,
      });
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-046 concurrent rotating refresh token race recovers via publication-lost without false reconnect-required",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = await ownedOrganization();
    await fixture.run(async () => {
      const bothArrived = createDeferredPromise<void>(context.signal);
      const winnerPersisted = createDeferredPromise<void>(context.signal);
      let inFlightRefreshes = 0;

      const { connector } = await connectConfiguredApi(fixture, {
        tokenEndpointAuthMethod: "none",
        refreshToken: "rotate-r1",
        refresh: async (attempt) => {
          inFlightRefreshes += 1;
          if (inFlightRefreshes === 2) {
            bothArrived.resolve();
          }
          await bothArrived.promise;
          if (attempt === 1) {
            return HttpResponse.json({
              access_token: "rotated-access-2",
              refresh_token: "rotate-r2",
              token_type: "Bearer",
              expires_in: 3600,
            });
          }
          await winnerPersisted.promise;
          return oauthError(400, "invalid_grant");
        },
      });
      const run = await connectorRun(fixture, connector.id);

      const firstRefresh = run.authorize(true);
      const secondRefresh = run.authorize(true);

      const winnerResult = await Promise.race([firstRefresh, secondRefresh]);
      expect(winnerResult).toMatchObject(authorizedWith("rotated-access-2"));
      winnerPersisted.resolve();

      const [firstResult, secondResult] = await Promise.all([
        firstRefresh,
        secondRefresh,
      ]);
      expect(firstResult).toMatchObject(authorizedWith("rotated-access-2"));
      expect(secondResult).toMatchObject(authorizedWith("rotated-access-2"));
      await expect(accountOf(fixture, connector.id)).resolves.toMatchObject({
        connectionStatus: "connected",
        reconnectReason: null,
      });
    });
  },
);

test(
  "webhooks-agent-firewall-auth-custom-oauth-047 stalled OIDC discovery during refresh times out without losing rotated tokens or stored identity",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = await ownedOrganization();
    await fixture.run(async () => {
      const { connector, refreshes } = await connectConfiguredApi(fixture, {
        refreshToken: "stalled-refresh-r1",
        rotatedRefreshToken: "stalled-refresh-r2",
        identity: identity("stalled-initial"),
        refreshIdentity: identity("stalled-refreshed"),
      });
      const run = await connectorRun(fixture, connector.id);

      // Hang OIDC discovery until the bounded refresh-identity AbortSignal fires.
      // Own the deferred with context.signal so TimeoutError is observed by the
      // abort listener rather than reported as an unhandled deferred rejection.
      const deadline: { controller?: AbortController } = {};
      const timeout = new DOMException(
        "Refresh identity discovery deadline",
        "TimeoutError",
      );
      context.mocks.abortSignal.timeout.mockImplementation((milliseconds) => {
        if (milliseconds !== 2000) {
          return undefined;
        }
        context.mocks.abortSignal.timeout.mockReset();
        deadline.controller = new AbortController();
        return deadline.controller.signal;
      });
      let discoveryAborted = false;
      server.use(
        http.get(
          "https://custom-oauth.example.test/.well-known/openid-configuration",
          ({ request }) => {
            if (!deadline.controller) {
              return HttpResponse.error();
            }
            const stalled = createDeferredPromise<Response>(context.signal);
            const onAbort = () => {
              discoveryAborted = true;
              if (!stalled.settled()) {
                stalled.resolve(HttpResponse.error());
              }
            };
            if (request.signal.aborted) {
              onAbort();
            } else {
              request.signal.addEventListener("abort", onAbort, { once: true });
            }
            deadline.controller.abort(timeout);
            return stalled.promise;
          },
          { once: true },
        ),
      );

      const refreshed = await run.authorize(true);
      expect(refreshed).toMatchObject(
        authorizedWith("custom-oauth-refreshed-access-token"),
      );
      expect(discoveryAborted).toBeTruthy();
      expect(deadline.controller?.signal.reason).toBe(timeout);
      await expect(accountOf(fixture, connector.id)).resolves.toMatchObject(
        connectedAs("stalled-initial"),
      );

      const followUp = await run.authorize(true);
      expect(followUp).toMatchObject(
        authorizedWith("custom-oauth-refreshed-access-token"),
      );
      expect(
        refreshes().map((form) => {
          return form.get("refresh_token");
        }),
      ).toStrictEqual(["stalled-refresh-r1", "stalled-refresh-r2"]);
    });
  },
);
