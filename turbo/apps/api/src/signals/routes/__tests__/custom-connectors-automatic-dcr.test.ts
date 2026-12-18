import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { object, string } from "zod";
import { testContext } from "../../../__tests__/test-context";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createBddApi } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockAutomaticMcpOAuthProvider,
} from "./helpers/api-bdd-connectors";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);

const LIFETIME_SECONDS = 600;

function stateOf(authorizationUrl: string): string {
  const state = new URL(authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected OAuth state");
  }
  return state;
}

/** The provider at `time` issues each registration a secret that lives ten minutes. */
function providerAt(endpoint: string, time: number) {
  mockNow(time);
  return mockAutomaticMcpOAuthProvider(context, {
    registration: "dcr",
    authentication: "oauth",
    endpoint,
    dcrClientSecretExpiresAt: Math.floor(time / 1000) + LIFETIME_SECONDS,
  });
}

/** An admin with an automatic DCR MCP connector and no connected accounts. */
async function automaticDcrConnector() {
  const start = now();
  const endpoint = `https://automatic-mcp-${randomUUID()}.example.test/server`;
  const first = providerAt(endpoint, start);
  const admin = bdd.user();
  const connector = await connectors.createCustomConnector(admin, {
    kind: "mcp",
    displayName: "Automatic research",
    endpoint: first.endpoint,
    transport: "streamable-http",
    authMode: "automatic",
    fields: [],
    headerInjections: [],
    queryInjections: [],
  });
  return { start, endpoint, first, admin, connector };
}

describe("Custom Automatic OAuth DCR retirement", () => {
  it("custom-connectors-automatic-dcr-001 (1/3) registers once on the first start without linking an account", async () => {
    const { first, admin, connector } = await automaticDcrConnector();

    await connectors.startCustomConnectorOAuth2(admin, connector.id);

    expect(first.registrationBodies).toHaveLength(1);
    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toStrictEqual([]);
  });

  it("custom-connectors-automatic-dcr-001 (2/3) replaces the expired first registration once without linking an account", async () => {
    const { start, endpoint, admin, connector } = await automaticDcrConnector();
    await connectors.startCustomConnectorOAuth2(admin, connector.id);

    const replacement = providerAt(
      endpoint,
      start + (LIFETIME_SECONDS + 1) * 1000,
    );
    await connectors.startCustomConnectorOAuth2(admin, connector.id);
    expect(replacement.registrationBodies).toHaveLength(1);
    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toStrictEqual([]);
  });

  it("custom-connectors-automatic-dcr-001 (3/3) replaces the second registration once and connects on completion", async () => {
    const { start, endpoint, first, admin, connector } =
      await automaticDcrConnector();
    await connectors.startCustomConnectorOAuth2(admin, connector.id);
    const replacement = providerAt(
      endpoint,
      start + (LIFETIME_SECONDS + 1) * 1000,
    );
    await connectors.startCustomConnectorOAuth2(admin, connector.id);

    const final = providerAt(
      endpoint,
      start + (LIFETIME_SECONDS * 2 + 2) * 1000,
    );
    const authorizationUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
    );
    expect(final.registrationBodies).toHaveLength(1);
    expect(first.registrationBodies).toHaveLength(1);
    expect(replacement.registrationBodies).toHaveLength(1);
    const completed =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(authorizationUrl),
        code: `code-${randomUUID()}`,
        iss: final.issuer,
      });
    expect(completed.body.status).toBe("success");
    const accounts = await connectors.listCustomConnectorAccounts(
      admin,
      connector.id,
    );
    expect(accounts).toHaveLength(1);
    expect(accounts[0]).toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });
  });

  it("accepts public DCR responses with null optional fields or an echoed client_secret", async () => {
    const endpoint = `https://automatic-mcp-${randomUUID()}.example.test/server`;
    const provider = mockAutomaticMcpOAuthProvider(context, {
      registration: "dcr",
      authentication: "oauth",
      endpoint,
      tokenEndpointAuthMethodsSupported: ["none"],
      dcrTokenEndpointAuthMethod: "none",
    });
    server.use(
      http.post(`${provider.issuer}/register`, () => {
        return HttpResponse.json({
          client_id: "automatic-dcr-client",
          client_secret: null,
          client_id_issued_at: null,
          client_secret_expires_at: null,
          token_endpoint_auth_method: "none",
          scope: null,
        });
      }),
    );

    const admin = bdd.user();
    const connector = await connectors.createCustomConnector(admin, {
      kind: "mcp",
      displayName: "Public DCR null fields",
      endpoint,
      transport: "streamable-http",
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });

    const firstAuthUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
    );
    const firstCompleted =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(firstAuthUrl),
        code: `code-${randomUUID()}`,
        iss: provider.issuer,
      });
    expect(firstCompleted.body.status).toBe("success");
    expect(provider.tokenAuthorizationHeaders[0]).toBeNull();
    expect(provider.tokenBodies[0]?.has("client_secret")).toBeFalsy();

    const secondEndpoint = `https://automatic-mcp-${randomUUID()}.example.test/server`;
    const secondProvider = mockAutomaticMcpOAuthProvider(context, {
      registration: "dcr",
      authentication: "oauth",
      endpoint: secondEndpoint,
      issuer: `https://issuer-${randomUUID()}.example.test`,
      tokenEndpointAuthMethodsSupported: ["none"],
      dcrTokenEndpointAuthMethod: "none",
    });
    server.use(
      http.post(`${secondProvider.issuer}/register`, () => {
        return HttpResponse.json({
          client_id: "automatic-dcr-client",
          client_secret: "unused-echoed-secret",
          token_endpoint_auth_method: "none",
          scope: "",
        });
      }),
    );
    const secondConnector = await connectors.createCustomConnector(admin, {
      kind: "mcp",
      displayName: "Public DCR echoed secret",
      endpoint: secondEndpoint,
      transport: "streamable-http",
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });
    const secondAuthUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      secondConnector.id,
    );
    const secondCompleted =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(secondAuthUrl),
        code: `code-${randomUUID()}`,
        iss: secondProvider.issuer,
      });
    expect(secondCompleted.body.status).toBe("success");
    expect(secondProvider.tokenAuthorizationHeaders[0]).toBeNull();
    expect(secondProvider.tokenBodies[0]?.has("client_secret")).toBeFalsy();
  });

  it("still rejects confidential DCR registration missing client_secret", async () => {
    const endpoint = `https://automatic-mcp-${randomUUID()}.example.test/server`;
    const provider = mockAutomaticMcpOAuthProvider(context, {
      registration: "dcr",
      authentication: "oauth",
      endpoint,
      tokenEndpointAuthMethodsSupported: ["client_secret_basic"],
      dcrTokenEndpointAuthMethod: "client_secret_basic",
    });
    server.use(
      http.post(`${provider.issuer}/register`, () => {
        return HttpResponse.json({
          client_id: "automatic-dcr-client",
          client_secret: null,
          token_endpoint_auth_method: "client_secret_basic",
        });
      }),
    );

    const admin = bdd.user();
    const connector = await connectors.createCustomConnector(admin, {
      kind: "mcp",
      displayName: "Missing secret confidential DCR",
      endpoint,
      transport: "streamable-http",
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });
    const started = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [400],
    );
    expect(started.body).toMatchObject({
      error: { code: "MCP_OAUTH_CLIENT_REGISTRATION_INVALID" },
    });
  });

  it("reuses an unrestricted DCR registration when a later connection introduces scopes", async () => {
    const endpoint = `https://automatic-mcp-${randomUUID()}.example.test/server`;
    const provider = mockAutomaticMcpOAuthProvider(context, {
      registration: "dcr",
      authentication: "oauth",
      endpoint,
      challengeScope: null,
      metadataScopes: [],
    });
    const admin = bdd.user();
    const connector = await connectors.createCustomConnector(admin, {
      kind: "mcp",
      displayName: "Unrestricted DCR scope evolution",
      endpoint,
      transport: "streamable-http",
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });

    const firstUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
    );
    const firstCompleted =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(firstUrl),
        code: `code-${randomUUID()}`,
        iss: provider.issuer,
      });
    expect(firstCompleted.body.status).toBe("success");
    expect(provider.registrationBodies).toHaveLength(1);

    provider.setChallengeScope("read write");
    const secondUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
      { intent: "add", displayName: "Second" },
    );
    const secondCompleted =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(secondUrl),
        code: `code-${randomUUID()}`,
        iss: provider.issuer,
      });
    expect(secondCompleted.body.status).toBe("success");
    expect(provider.registrationBodies).toHaveLength(1);
  });

  it("reuses a DCR registration without offline_access when the AS omits it or advertises it later", async () => {
    const endpoint = `https://automatic-mcp-${randomUUID()}.example.test/server`;
    const provider = mockAutomaticMcpOAuthProvider(context, {
      registration: "dcr",
      authentication: "oauth",
      endpoint,
      challengeScope: "read",
      metadataScopes: ["read"],
      authorizationServerScopes: ["read", "offline_access"],
    });
    const requestedRegistrationScopes: (string | undefined)[] = [];
    const registrationRequestSchema = object({
      scope: string().optional(),
    });
    server.use(
      http.post(`${provider.issuer}/register`, async ({ request }) => {
        const parsed = registrationRequestSchema.parse(await request.json());
        requestedRegistrationScopes.push(parsed.scope);
        return HttpResponse.json({
          client_id: "automatic-dcr-client",
          client_secret: "automatic-dcr-secret",
          token_endpoint_auth_method: "client_secret_basic",
          scope: "read",
        });
      }),
    );

    const admin = bdd.user();
    const connector = await connectors.createCustomConnector(admin, {
      kind: "mcp",
      displayName: "DCR offline_access reuse",
      endpoint,
      transport: "streamable-http",
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });

    const firstUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
    );
    expect(requestedRegistrationScopes).toStrictEqual(["read offline_access"]);
    expect(new URL(firstUrl).searchParams.get("scope")).toBe("read");
    const firstCompleted =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(firstUrl),
        code: `code-${randomUUID()}`,
        iss: provider.issuer,
      });
    expect(firstCompleted.body.status).toBe("success");

    const secondUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
      { intent: "add", displayName: "Second" },
    );
    expect(new URL(secondUrl).searchParams.get("scope")).toBe("read");
    const secondCompleted =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(secondUrl),
        code: `code-${randomUUID()}`,
        iss: provider.issuer,
      });
    expect(secondCompleted.body.status).toBe("success");
    expect(requestedRegistrationScopes).toHaveLength(1);
  });
});
