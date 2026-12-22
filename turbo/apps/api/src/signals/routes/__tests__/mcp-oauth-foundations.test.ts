import { Buffer } from "node:buffer";
import { randomUUID } from "node:crypto";
import { brotliCompressSync, deflateSync, gzipSync } from "node:zlib";
import { createBddApi } from "./helpers/api-bdd";
import { setupApp } from "../../../__tests__/test-helpers";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";
import { number, object, string, union } from "zod";
import { mcpOAuthContract } from "@okouai/api-contracts/contracts/mcp-oauth";
import { testContext, accept } from "../../../__tests__/test-context";
import { server } from "../../../mocks/server";
import { mockEnv } from "../../../lib/env";
import { mcpOAuthClientMetadataRoutes } from "../mcp-oauth-client-metadata";
import {
  createConnectorBddApi,
  mockAutomaticMcpOAuthProvider,
  mockOAuthProviderDns,
} from "./helpers/api-bdd-connectors";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);

type ProviderOptions = Parameters<typeof mockAutomaticMcpOAuthProvider>[1];

function uniqueEndpoint(): string {
  return `https://automatic-mcp-${randomUUID()}.example.test/server`;
}

function uniqueIssuer(): string {
  return `https://issuer-${randomUUID()}.example.test`;
}

/** CIMD client IDs must be HTTPS, so publish them from the hosted API origin. */
function useHostedApiOrigin(): void {
  mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
}

function installProvider(options: ProviderOptions) {
  useHostedApiOrigin();
  return mockAutomaticMcpOAuthProvider(context, {
    endpoint: uniqueEndpoint(),
    issuer: uniqueIssuer(),
    ...options,
  });
}

async function createAutomaticConnector(
  admin: ReturnType<typeof bdd.user>,
  endpoint: string,
) {
  return await connectors.createCustomConnector(admin, {
    kind: "mcp",
    displayName: "Automatic research",
    endpoint,
    transport: "streamable-http",
    authMode: "automatic",
    fields: [],
    headerInjections: [],
    queryInjections: [],
  });
}

function stateOf(authorizationUrl: string): string {
  const state = new URL(authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected OAuth state");
  }
  return state;
}

async function authorizationScopeFor(options: ProviderOptions) {
  const provider = installProvider(options);
  const admin = bdd.user();
  const connector = await createAutomaticConnector(admin, provider.endpoint);
  const authorizationUrl = await connectors.startCustomConnectorOAuth2(
    admin,
    connector.id,
  );
  return {
    provider,
    params: new URL(authorizationUrl).searchParams,
  };
}

async function connectMixedConnector(registration: "cimd" | "dcr") {
  const provider = installProvider({
    registration,
    authentication: "mixed",
    metadataScopes: ["read", "write"],
  });
  const admin = bdd.user();
  const connector = await createAutomaticConnector(admin, provider.endpoint);
  const authorizationUrl = await connectors.startCustomConnectorOAuth2(
    admin,
    connector.id,
  );
  const params = new URL(authorizationUrl).searchParams;
  const completed =
    await connectors.completeCustomConnectorOAuth2CallbackResult({
      state: stateOf(authorizationUrl),
      code: `code-${randomUUID()}`,
      iss: provider.issuer,
    });
  const accounts = await connectors.listCustomConnectorAccounts(
    admin,
    connector.id,
  );
  return { params, completed, accounts };
}

describe("MCP OAuth foundations", () => {
  it("mcp-oauth-foundations-015 publishes the Okou client metadata document from configured origins", async () => {
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    mockEnv("APP_URL", "https://app.okou.ai");
    const client = setupApp({
      context,
      routes: mcpOAuthClientMetadataRoutes,
    })(mcpOAuthContract);

    const response = await accept(client.okouClientMetadata(), [200]);

    expect(response.body).toStrictEqual({
      client_id: "https://api.okou.ai/api/oauth/mcp/client-metadata/okou.json",
      client_name: "Okou",
      client_uri: "https://app.okou.ai/",
      redirect_uris: [
        "https://app.okou.ai/connectors/custom/callback",
        "https://api.okou.ai/api/connectors/automatic/callback",
      ],
      grant_types: ["authorization_code", "refresh_token"],
      response_types: ["code"],
      application_type: "web",
      token_endpoint_auth_method: "none",
    });
  });

  it("mcp-oauth-foundations-001 adds offline access offered only by the authorization server to the challenge scope", async () => {
    const { params } = await authorizationScopeFor({
      registration: "cimd",
      authentication: "oauth",
      challengeScope: "graph:read",
      metadataScopes: ["graph:read", "media:read"],
      authorizationServerScopes: [
        "graph:read",
        "media:read",
        "offline_access",
        "admin",
      ],
    });

    expect(params.get("scope")).toBe("graph:read offline_access");
  });

  it("mcp-oauth-foundations-002 uses the resource scopes when the challenge has none", async () => {
    const { params } = await authorizationScopeFor({
      registration: "cimd",
      authentication: "oauth",
      challengeScope: null,
      metadataScopes: ["graph:read", "media:read"],
      authorizationServerScopes: ["graph:read", "media:read", "offline_access"],
    });

    expect(params.get("scope")).toBe("graph:read media:read offline_access");
  });

  it("mcp-oauth-foundations-004 does not add offline access the authorization server does not offer", async () => {
    const { params } = await authorizationScopeFor({
      registration: "cimd",
      authentication: "oauth",
      challengeScope: "graph:read",
      authorizationServerScopes: ["graph:read", "admin"],
    });

    expect(params.get("scope")).toBe("graph:read");
  });

  it("mcp-oauth-foundations-008 registers the DCR client with the same offline-access scope", async () => {
    const { params, provider } = await authorizationScopeFor({
      registration: "dcr",
      authentication: "oauth",
      challengeScope: "graph:read",
      authorizationServerScopes: ["graph:read", "offline_access", "admin"],
    });

    expect(params.get("scope")).toBe("graph:read offline_access");
    expect(provider.registrationBodies).toHaveLength(1);
    expect(provider.registrationBodies[0]?.scope).toBe(
      "graph:read offline_access",
    );
  });

  it("mcp-oauth-foundations-009 leaves the scope to the provider when no resource scopes are advertised", async () => {
    const { params } = await authorizationScopeFor({
      registration: "cimd",
      authentication: "oauth",
      challengeScope: null,
      metadataScopes: [],
      authorizationServerScopes: ["offline_access", "admin"],
    });

    expect(params.has("scope")).toBeFalsy();
  });

  it("mcp-oauth-foundations-010 connects a publicly initializable MCP server through CIMD", async () => {
    const { params, completed, accounts } = await connectMixedConnector("cimd");

    expect(params.get("scope")).toBe("read write");
    expect(params.get("client_id")).toBe(
      "https://api.okou.ai/api/oauth/mcp/client-metadata/okou.json",
    );
    expect(completed.body.status).toBe("success");
    expect(accounts).toHaveLength(1);
    expect(accounts[0]).toMatchObject({
      connectionStatus: "connected",
      oauthScopes: ["read", "write"],
    });
  });

  it("mcp-oauth-foundations-011 connects a publicly initializable MCP server through DCR", async () => {
    const { params, completed, accounts } = await connectMixedConnector("dcr");

    expect(params.get("scope")).toBe("read write");
    expect(params.get("client_id")).toBe("automatic-dcr-client");
    expect(completed.body.status).toBe("success");
    expect(accounts).toHaveLength(1);
    expect(accounts[0]).toMatchObject({
      connectionStatus: "connected",
      oauthScopes: ["read", "write"],
    });
  });

  it("mcp-oauth-foundations-012 keeps the connected account when reconnect metadata is unavailable", async () => {
    const endpoint = uniqueEndpoint();
    const issuer = uniqueIssuer();
    useHostedApiOrigin();
    const provider = mockAutomaticMcpOAuthProvider(context, {
      registration: "cimd",
      authentication: "oauth",
      endpoint,
      issuer,
    });
    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, endpoint);
    const authorizationUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
    );
    const completed =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(authorizationUrl),
        code: `code-${randomUUID()}`,
        iss: provider.issuer,
      });
    expect(completed.body.status).toBe("success");
    const before = await connectors.listCustomConnectorAccounts(
      admin,
      connector.id,
    );
    const [account] = before;
    if (!account) {
      throw new Error("Expected a connected account");
    }

    mockAutomaticMcpOAuthProvider(context, {
      registration: "cimd",
      authentication: "oauth",
      endpoint,
      issuer,
      resourceMetadataStatus: 503,
    });
    const reconnect = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [502],
      { intent: "reconnect", connectionId: account.id },
    );

    expect(reconnect.status).toBe(502);
    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toStrictEqual(before);
  });

  it("mcp-oauth-foundations-014 connects a public MCP server whose optional metadata is an HTML page", async () => {
    const provider = installProvider({
      registration: "none",
      authentication: "none",
    });
    server.use(
      http.get(
        new URL("/.well-known/oauth-protected-resource", provider.endpoint)
          .href,
        () => {
          return new HttpResponse("<!doctype html><title>Docs</title>", {
            status: 200,
            headers: { "content-type": "text/html" },
          });
        },
      ),
    );
    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, provider.endpoint);

    const response = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [200],
    );

    expect(response.status).toBe(200);
    if (!("result" in response.body)) {
      throw new Error("Expected an OAuth start result");
    }
    expect(response.body.result).toBe("connected");
    const accounts = await connectors.listCustomConnectorAccounts(
      admin,
      connector.id,
    );
    expect(accounts).toHaveLength(1);
    expect(accounts[0]).toMatchObject({
      connectionStatus: "connected",
      oauthScopes: null,
    });
  });

  it("mcp-oauth-foundations-017 rejects an insecure resource metadata URL before any token request", async () => {
    const provider = installProvider({
      registration: "cimd",
      authentication: "oauth",
      challengeHeader:
        'Bearer resource_metadata="http://oauth.example.com/metadata", scope="read write"',
    });
    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, provider.endpoint);

    const response = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [400],
    );

    expect(response.body).toStrictEqual({
      error: {
        code: "MCP_OAUTH_UNSAFE_URL",
        message:
          "Automatic MCP OAuth setup failed. Check the server's OAuth configuration or choose another authentication method.",
      },
    });
    expect(provider.tokenBodies).toHaveLength(0);
  });

  it.each([
    {
      id: "pf-303",
      kind: "loopback hostname",
      origin: "https://localhost",
      status: 400,
      code: "MCP_OAUTH_UNSAFE_URL",
    },
    {
      id: "pf-304",
      kind: "private IPv4 hostname",
      origin: "https://10.0.0.1",
      status: 502,
      code: "MCP_OAUTH_PROVIDER_UNAVAILABLE",
    },
    {
      id: "pf-305",
      kind: "private IPv6 hostname",
      origin: "https://[fd00::1]",
      status: 502,
      code: "MCP_OAUTH_PROVIDER_UNAVAILABLE",
    },
  ] as const)(
    "$id refuses $kind metadata without fetching it or adding an OAuth account",
    async ({ origin, status, code }) => {
      const marker = "unavailable-provider-metadata";
      const provider = installProvider({
        registration: "cimd",
        authentication: "oauth",
        challengeHeader: `Bearer resource_metadata="${origin}/${marker}"`,
      });
      let metadataReads = 0;
      server.use(
        http.get(`*/${marker}`, () => {
          metadataReads += 1;
          return HttpResponse.json({});
        }),
      );
      const owner = bdd.user();
      const connector = await createAutomaticConnector(
        owner,
        provider.endpoint,
      );
      const result = await connectors.requestStartCustomConnectorOAuth2(
        owner,
        connector.id,
        [status],
      );
      expect(result.body).toMatchObject({ error: { code } });
      expect(metadataReads).toBe(0);
      expect(provider.tokenBodies).toStrictEqual([]);
      await expect(
        connectors.listCustomConnectorAccounts(owner, connector.id),
      ).resolves.toStrictEqual([]);
    },
  );

  it("mcp-oauth-foundations-020 follows three same-origin metadata redirects", async () => {
    const issuer = uniqueIssuer();
    const endpoint = uniqueEndpoint();
    useHostedApiOrigin();
    mockAutomaticMcpOAuthProvider(context, {
      registration: "cimd",
      authentication: "oauth",
      endpoint,
      issuer,
      challengeHeader:
        'Bearer resource_metadata="https://oauth.example.com/redirect/0", scope="read write"',
    });
    mockOAuthProviderDns(context, ["https://oauth.example.com"]);
    const fetchedSteps: number[] = [];
    server.use(
      http.get("https://oauth.example.com/redirect/:step", ({ params }) => {
        const step = Number(params.step);
        fetchedSteps.push(step);
        if (step < 3) {
          return new HttpResponse(null, {
            status: 302,
            headers: {
              location: `https://oauth.example.com/redirect/${step + 1}`,
            },
          });
        }
        return HttpResponse.json({
          resource: endpoint,
          authorization_servers: [issuer],
          scopes_supported: ["read", "write"],
        });
      }),
    );
    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, endpoint);

    const response = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [200],
    );

    if (
      !("result" in response.body) ||
      response.body.result !== "authorization"
    ) {
      throw new Error("Expected an OAuth authorization start");
    }
    const authorizationUrl = new URL(response.body.authorizationUrl);
    expect(`${authorizationUrl.origin}${authorizationUrl.pathname}`).toBe(
      `${issuer}/authorize`,
    );
    expect(response.body.connectionId).toBeTruthy();
    expect(response.body.oauthAttemptId).toBeTruthy();
    expect(fetchedSteps).toStrictEqual([0, 1, 2, 3]);
  });

  it("mcp-oauth-foundations-026 drops the bearer token when userinfo redirects to another origin", async () => {
    const provider = installProvider({
      registration: "cimd",
      authentication: "oauth",
      initialAccessToken: "secret",
      userInfoEndpoint: "https://oauth.example.com/redirect",
      identity: { subject: "redirect-user" },
    });
    mockOAuthProviderDns(context, ["https://metadata.example.com"]);
    const userInfoAuthorizations: (string | null)[] = [];
    server.use(
      http.get("https://oauth.example.com/redirect", ({ request }) => {
        userInfoAuthorizations.push(request.headers.get("authorization"));
        return new HttpResponse(null, {
          status: 302,
          headers: { location: "https://metadata.example.com/document" },
        });
      }),
      http.get("https://metadata.example.com/document", ({ request }) => {
        userInfoAuthorizations.push(request.headers.get("authorization"));
        return HttpResponse.json({
          sub: "redirect-user",
          preferred_username: "redirect-userinfo-name",
        });
      }),
    );
    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, provider.endpoint);
    const authorizationUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
    );

    const completed =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(authorizationUrl),
        code: `code-${randomUUID()}`,
        iss: provider.issuer,
      });

    expect(completed.status).toBe(200);
    expect(completed.body).toStrictEqual({
      status: "success",
      username: null,
      customConnectorId: connector.id,
    });
    expect(userInfoAuthorizations).toStrictEqual(["Bearer secret", null]);
    const accounts = await connectors.listCustomConnectorAccounts(
      admin,
      connector.id,
    );
    expect(accounts).toHaveLength(1);
    expect(accounts[0]).toMatchObject({
      externalId: "redirect-user",
      externalUsername: "redirect-userinfo-name",
      externalEmail: null,
    });
  });

  it("falls back to origin RFC 8414 discovery for MCP 2025-03-26 servers without PRM", async () => {
    useHostedApiOrigin();
    const origin = `https://legacy-mcp-${randomUUID()}.example.test`;
    const endpoint = `${origin}/mcp`;
    mockOAuthProviderDns(context, [origin]);
    server.use(
      http.post(endpoint, () => {
        return new HttpResponse(null, {
          status: 401,
          headers: { "www-authenticate": 'Bearer scope="read"' },
        });
      }),
      http.get(`${origin}/.well-known/oauth-protected-resource/mcp`, () => {
        return new HttpResponse(null, { status: 404 });
      }),
      http.get(`${origin}/.well-known/oauth-protected-resource`, () => {
        return new HttpResponse(null, { status: 404 });
      }),
      http.get(`${origin}/.well-known/oauth-authorization-server`, () => {
        return HttpResponse.json({
          issuer: origin,
          authorization_endpoint: `${origin}/authorize`,
          token_endpoint: `${origin}/token`,
          response_types_supported: ["code"],
          grant_types_supported: ["authorization_code", "refresh_token"],
          code_challenge_methods_supported: ["S256"],
          token_endpoint_auth_methods_supported: ["none"],
          authorization_response_iss_parameter_supported: true,
          client_id_metadata_document_supported: true,
        });
      }),
      http.post(`${origin}/token`, () => {
        return HttpResponse.json({
          access_token: "legacy-mcp-access-token",
          refresh_token: "legacy-mcp-refresh-token",
          token_type: "Bearer",
          expires_in: 3600,
          scope: "read",
        });
      }),
    );

    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, endpoint);
    const authorizationUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
    );
    const parsedAuth = new URL(authorizationUrl);
    expect(`${parsedAuth.origin}${parsedAuth.pathname}`).toBe(
      `${origin}/authorize`,
    );
    expect(parsedAuth.searchParams.get("resource")).toBe(endpoint);

    const completed =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(authorizationUrl),
        code: `code-${randomUUID()}`,
        iss: origin,
      });
    expect(completed.body.status).toBe("success");
    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toMatchObject([
      { connectionStatus: "connected", oauthScopes: ["read"] },
    ]);
  });

  it("rejects cross-origin issuer metadata during origin RFC 8414 fallback", async () => {
    useHostedApiOrigin();
    const origin = `https://legacy-mismatch-${randomUUID()}.example.test`;
    const endpoint = `${origin}/mcp`;
    mockOAuthProviderDns(context, [origin]);
    server.use(
      http.post(endpoint, () => {
        return new HttpResponse(null, {
          status: 401,
          headers: { "www-authenticate": "Bearer" },
        });
      }),
      http.get(`${origin}/.well-known/oauth-protected-resource/mcp`, () => {
        return new HttpResponse(null, { status: 404 });
      }),
      http.get(`${origin}/.well-known/oauth-protected-resource`, () => {
        return new HttpResponse(null, { status: 404 });
      }),
      http.get(`${origin}/.well-known/oauth-authorization-server`, () => {
        return HttpResponse.json({
          issuer: "https://foreign-issuer.example.test",
          authorization_endpoint: "https://foreign-issuer.example.test/auth",
          token_endpoint: "https://foreign-issuer.example.test/token",
          response_types_supported: ["code"],
          code_challenge_methods_supported: ["S256"],
          token_endpoint_auth_methods_supported: ["none"],
          client_id_metadata_document_supported: true,
        });
      }),
    );

    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, endpoint);
    const started = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [400],
    );
    expect(started.body).toMatchObject({
      error: { code: "MCP_OAUTH_DISCOVERY_INVALID" },
    });
    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toStrictEqual([]);
  });

  it("accepts trailing-slash equivalence in either direction between PRM authorization_servers and AS issuer", async () => {
    const provider = installProvider({
      registration: "cimd",
      authentication: "oauth",
    });
    provider.advertiseAuthorizationServers([`${provider.issuer}/`]);
    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, provider.endpoint);

    const authorizationUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
    );
    const completed =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(authorizationUrl),
        code: `code-${randomUUID()}`,
        iss: provider.issuer,
      });

    expect(completed.body.status).toBe("success");
    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toMatchObject([{ connectionStatus: "connected" }]);

    const secondIssuer = uniqueIssuer();
    const secondProvider = installProvider({
      registration: "cimd",
      authentication: "oauth",
      issuer: secondIssuer,
      metadataIssuer: `${secondIssuer}/`,
    });
    const secondConnector = await createAutomaticConnector(
      admin,
      secondProvider.endpoint,
    );

    const secondAuthUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      secondConnector.id,
    );
    const secondCompleted =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(secondAuthUrl),
        code: `code-${randomUUID()}`,
        iss: `${secondIssuer}/`,
      });

    expect(secondCompleted.body.status).toBe("success");
    await expect(
      connectors.listCustomConnectorAccounts(admin, secondConnector.id),
    ).resolves.toMatchObject([{ connectionStatus: "connected" }]);
  });

  it("connects IPv4-only hosts when AAAA lookup fails transiently and reports total DNS timeout as unavailable", async () => {
    const provider = installProvider({
      registration: "cimd",
      authentication: "oauth",
    });
    const endpointHost = new URL(provider.endpoint).hostname;
    const prevResolve6 = context.mocks.dns.resolve6.getMockImplementation();
    context.mocks.dns.resolve6.mockImplementation(async (hostname) => {
      if (hostname === endpointHost) {
        const error = Object.assign(new Error("queryAaaa ESERVFAIL"), {
          code: "ESERVFAIL",
        });
        throw error;
      }
      return (await prevResolve6?.(hostname)) ?? [];
    });

    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, provider.endpoint);
    const started = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [200],
    );
    expect(started.body).toMatchObject({ result: "authorization" });

    const timedOutEndpoint = uniqueEndpoint();
    const timedOutHost = new URL(timedOutEndpoint).hostname;
    const prevResolve4 = context.mocks.dns.resolve4.getMockImplementation();
    context.mocks.dns.resolve4.mockImplementation(async (hostname) => {
      if (hostname === timedOutHost) {
        throw Object.assign(new Error("queryA ETIMEOUT"), {
          code: "ETIMEOUT",
        });
      }
      return (await prevResolve4?.(hostname)) ?? [];
    });
    const prevResolve6Again =
      context.mocks.dns.resolve6.getMockImplementation();
    context.mocks.dns.resolve6.mockImplementation(async (hostname) => {
      if (hostname === timedOutHost) {
        throw Object.assign(new Error("queryAaaa ETIMEOUT"), {
          code: "ETIMEOUT",
        });
      }
      return (await prevResolve6Again?.(hostname)) ?? [];
    });

    const unreachable = await createAutomaticConnector(admin, timedOutEndpoint);
    const failed = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      unreachable.id,
      [502],
    );
    expect(failed.body).toMatchObject({
      error: { code: "MCP_OAUTH_PROVIDER_UNAVAILABLE" },
    });
  });

  it("completes no-auth discovery when initialize responds with an open text/event-stream", async () => {
    const endpoint = uniqueEndpoint();
    mockOAuthProviderDns(context, [endpoint]);
    const encoder = new TextEncoder();
    const rpcSchema = object({
      id: union([string(), number()]).optional(),
      method: string(),
    }).passthrough();
    let openController: ReadableStreamDefaultController<Uint8Array> | null =
      null;
    let streamOpened = false;
    onTestFinished(() => {
      openController?.close();
    });
    server.use(
      http.get(endpoint, () => {
        return new HttpResponse(null, {
          status: 405,
          headers: { allow: "POST" },
        });
      }),
      http.post(endpoint, async ({ request }) => {
        const body = rpcSchema.parse(await request.json());
        if (body.method === "notifications/initialized") {
          return new HttpResponse(null, { status: 202 });
        }
        const stream = new ReadableStream<Uint8Array>({
          start(controller) {
            streamOpened = true;
            openController = controller;
            const payload = JSON.stringify({
              jsonrpc: "2.0",
              id: body.id ?? 0,
              result: {
                protocolVersion: "2025-06-18",
                capabilities: { tools: {} },
                serverInfo: { name: "Streaming Public MCP", version: "1.0.0" },
              },
            });
            controller.enqueue(
              encoder.encode(`event: message\ndata: ${payload}\n\n`),
            );
          },
          cancel() {
            openController = null;
          },
        });
        return new HttpResponse(stream, {
          status: 200,
          headers: { "content-type": "text/event-stream" },
        });
      }),
      http.get(
        new URL(
          `/.well-known/oauth-protected-resource${new URL(endpoint).pathname}`,
          endpoint,
        ).href,
        () => {
          return new HttpResponse(null, { status: 404 });
        },
      ),
      http.get(
        new URL("/.well-known/oauth-protected-resource", endpoint).href,
        () => {
          return new HttpResponse(null, { status: 404 });
        },
      ),
    );

    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, endpoint);
    const started = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [200],
    );
    expect(started.body).toMatchObject({ result: "connected" });
    expect(streamOpened).toBeTruthy();
  });

  function installCompressedDiscovery(
    encoding: string,
    compress: (body: Buffer) => Buffer,
    decodedSize: number,
  ) {
    const provider = installProvider({
      registration: "cimd",
      authentication: "oauth",
    });
    const prmUrl = new URL("/oauth-resource", provider.endpoint).href;
    const metadata = JSON.stringify({
      resource: provider.endpoint,
      authorization_servers: [provider.issuer],
      scopes_supported: ["read", "write"],
    }).padEnd(decodedSize);
    const compressed = compress(Buffer.from(metadata));
    server.use(
      http.post(provider.endpoint, () => {
        return new HttpResponse(null, {
          status: 401,
          headers: {
            "www-authenticate": `Bearer resource_metadata="${prmUrl}", scope="read write"`,
            "content-encoding": encoding,
          },
        });
      }),
      http.get(prmUrl, () => {
        return new HttpResponse(new Uint8Array(compressed), {
          status: 200,
          headers: {
            "content-type": "application/json",
            "content-encoding": encoding,
          },
        });
      }),
    );

    return provider;
  }

  it.each([
    { encoding: "gzip", compress: gzipSync },
    { encoding: "deflate", compress: deflateSync },
    { encoding: "br", compress: brotliCompressSync },
  ])(
    "accepts an empty challenge and 64 KiB of decoded $encoding OAuth metadata",
    async ({ encoding, compress }) => {
      const provider = installCompressedDiscovery(
        encoding,
        compress,
        64 * 1024,
      );
      const admin = bdd.user();
      const connector = await createAutomaticConnector(
        admin,
        provider.endpoint,
      );
      const authorizationUrl = await connectors.startCustomConnectorOAuth2(
        admin,
        connector.id,
      );
      const completed =
        await connectors.completeCustomConnectorOAuth2CallbackResult({
          state: stateOf(authorizationUrl),
          code: `code-${randomUUID()}`,
          iss: provider.issuer,
        });
      expect(completed.body.status).toBe("success");
    },
  );

  it("rejects OAuth metadata one byte over the decoded limit even when the wire body fits", async () => {
    const provider = installCompressedDiscovery(
      "gzip",
      gzipSync,
      64 * 1024 + 1,
    );
    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, provider.endpoint);
    const result = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [400],
    );
    expect(result.body).toMatchObject({
      error: { code: "MCP_OAUTH_DISCOVERY_INVALID" },
    });
  });
});
