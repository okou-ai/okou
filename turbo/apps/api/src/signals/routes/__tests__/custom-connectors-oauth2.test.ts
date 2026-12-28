import { startOAuth, completeRedirect } from "./helpers/connector-oauth-client";
import { randomUUID } from "node:crypto";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { customConnectorOAuth2Contract } from "@okouai/api-contracts/contracts/custom-connectors";
import { HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { connectorAccountRoutes } from "../connector-accounts";
import { customConnectorOAuth2Routes } from "../custom-connectors-oauth2";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockCustomConnectorOAuth2Provider,
} from "./helpers/api-bdd-connectors";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const APP_CALLBACK = "https://app.okou.ai/connectors/custom/callback";

type Provider = ReturnType<typeof mockCustomConnectorOAuth2Provider>;

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return headers;
}

function useHostedOrigins() {
  mockEnv("APP_URL", "https://app.okou.ai");
  mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
}

async function createStaticOAuthConnector(
  owner: ApiTestUser,
  provider: Provider,
  options: {
    readonly clientId?: string;
    readonly authorizationParams?: Readonly<Record<string, string>>;
  } = {},
) {
  return await connectors.createCustomConnector(owner, {
    displayName: "Static OAuth",
    prefixTemplates: [`https://static-${randomUUID()}.example.test/`],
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
      clientId: options.clientId ?? "static-client-id",
      clientSecret: "static-client-secret",
      authorizationUrl: provider.authorizationUrl,
      tokenUrl: provider.tokenUrl,
      tokenEndpointAuthMethod: "client_secret_post",
      pkceMethod: "S256",
      scopes: ["read"],
      authorizationParams: { ...options.authorizationParams },
    },
  });
}

function oauthClient() {
  return setupApp({ context, routes: customConnectorOAuth2Routes })(
    customConnectorOAuth2Contract,
  );
}

async function startAuthorization(
  owner: ApiTestUser,
  connectorId: string,
  native: boolean | "ios-https" | "android-https" = false,
) {
  const nativeCallback =
    native === true
      ? ("ios-https" as const)
      : native === false
        ? undefined
        : native;
  const response = await accept(
    startOAuth(
      context,
      ({ extraHeaders, completion }) => {
        return oauthClient().start({
          extraHeaders,
          params: { id: connectorId },
          headers: {
            ...signIn(owner),
            ...(nativeCallback
              ? { "x-okou-native-connector-callback": nativeCallback }
              : {}),
          },
          body: { completion, account: { intent: "add" } },
        });
      },
      {
        native: !!nativeCallback,
        login: () => {
          return signIn(owner);
        },
      },
    ),
    [200],
  );
  if (response.body.result !== "authorization") {
    throw new Error("Expected a custom OAuth authorization redirect");
  }
  return response.body;
}

function stateOf(authorizationUrl: string): string {
  const state = new URL(authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected OAuth state");
  }
  return state;
}

describe("Custom connector OAuth callbacks", () => {
  it("custom-connectors-oauth2-003 lists the editable OAuth configuration without the client secret", async () => {
    const provider = mockCustomConnectorOAuth2Provider(context);
    const owner = bdd.user();
    const created = await createStaticOAuthConnector(owner, provider, {
      authorizationParams: {
        audience: "https://static-api.example.test",
        prompt: "consent",
      },
    });

    const listed = await connectors.listCustomConnectors(owner);
    const detail = await connectors.readCustomConnector(owner, created.id);

    expect(
      listed.find((connector) => {
        return connector.id === created.id;
      }),
    ).toStrictEqual(detail);
    expect(detail).toMatchObject({
      oauthConfig: {
        providerAdapter: "standard",
        clientId: "static-client-id",
        authorizationUrl: provider.authorizationUrl,
        tokenUrl: provider.tokenUrl,
        tokenEndpointAuthMethod: "client_secret_post",
        pkceMethod: "S256",
        scopes: ["read"],
        authorizationParams: {
          audience: "https://static-api.example.test",
          prompt: "consent",
        },
      },
    });
    expect(JSON.stringify(detail)).not.toContain("static-client-secret");
  });

  it("custom-connectors-oauth2-001 returns a consented attempt to iOS", async () => {
    useHostedOrigins();
    const provider = mockCustomConnectorOAuth2Provider(context, {
      initialScope: "read",
    });
    const owner = bdd.user();
    const connector = await createStaticOAuthConnector(owner, provider);

    const started = await startAuthorization(owner, connector.id, true);
    const callback =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(started.authorizationUrl),
        code: `code-${randomUUID()}`,
      });
    const receipt = await accept(
      setupApp({ context, routes: connectorAccountRoutes })(
        connectorAccountsContract,
      ).oauthCompletion({
        headers: signIn(owner),
        params: { attemptId: started.oauthAttemptId },
        query: { kind: "custom", customConnectorId: connector.id },
      }),
      [200],
    );

    expect(started.nativeCallbackUrl).toBe(
      `https://app.okou.ai/native/connector-authorization?attemptId=${started.oauthAttemptId}`,
    );
    expect(callback.body).toMatchObject({
      status: "success",
      customConnectorId: connector.id,
      nativeAppReturn: {
        platform: "ios",
        attemptId: started.oauthAttemptId,
        httpsHost: "app.okou.ai",
      },
    });
    expect(receipt.status).toBe(200);
  });

  it("keeps the custom connector identity on a native browser result redirect", async () => {
    useHostedOrigins();
    const owner = bdd.user();
    const provider = mockCustomConnectorOAuth2Provider(context);
    const connector = await createStaticOAuthConnector(owner, provider);
    const started = await startAuthorization(owner, connector.id, true);
    const direct = await accept(
      oauthClient().callback({
        query: {
          state: stateOf(started.authorizationUrl),
          code: "native-browser-code",
        },
      }),
      [307],
    );
    expect(provider.tokenBodies).toHaveLength(0);
    const result = await accept(
      completeRedirect(
        context,
        direct,
        started.oauthAttemptId,
        started.nativeCallbackUrl,
      ),
      [200],
    );
    expect(result.body).toMatchObject({
      status: "success",
      customConnectorId: connector.id,
      nativeAppReturn: { attemptId: started.oauthAttemptId },
    });
  });

  it("returns Android custom connector metadata and redirects direct callbacks to the App Link URL", async () => {
    useHostedOrigins();
    const owner = bdd.user();
    const provider = mockCustomConnectorOAuth2Provider(context, {
      initialScope: "read",
    });
    const connector = await createStaticOAuthConnector(owner, provider);

    const jsonStarted = await startAuthorization(
      owner,
      connector.id,
      "android-https",
    );
    expect(jsonStarted.nativeCallbackUrl).toBe(
      `https://app.okou.ai/native/connector-authorization?attemptId=${jsonStarted.oauthAttemptId}&platform=android`,
    );
    const jsonCallback =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(jsonStarted.authorizationUrl),
        code: `code-${randomUUID()}`,
      });
    expect(jsonCallback.body).toMatchObject({
      status: "success",
      customConnectorId: connector.id,
      nativeAppReturn: {
        platform: "android",
        attemptId: jsonStarted.oauthAttemptId,
        httpsHost: "app.okou.ai",
      },
    });

    const directStarted = await startAuthorization(
      owner,
      connector.id,
      "android-https",
    );
    const directCallback = await accept(
      oauthClient().callback({
        query: {
          state: stateOf(directStarted.authorizationUrl),
          code: "android-direct-code",
        },
      }),
      [307],
    );
    const result = await accept(
      completeRedirect(
        context,
        directCallback,
        directStarted.oauthAttemptId,
        directStarted.nativeCallbackUrl,
      ),
      [200],
    );
    expect(result.body).toMatchObject({
      nativeAppReturn: {
        platform: "android",
        attemptId: directStarted.oauthAttemptId,
      },
    });
    expect(directCallback.headers.get("cache-control")).toBe("no-store");
    expect(directCallback.headers.get("referrer-policy")).toBe("no-referrer");
    expect(
      directCallback.headers.get("x-okou-native-connector-attempt"),
    ).toBeNull();
    expect(
      directCallback.headers.get("x-okou-native-connector-platform"),
    ).toBeNull();
    expect(
      directCallback.headers.get("x-okou-native-connector-https-host"),
    ).toBeNull();
  });

  it("custom-connectors-oauth2-004 uses the Okou App callback for authorization and token exchange", async () => {
    useHostedOrigins();
    const provider = mockCustomConnectorOAuth2Provider(context, {
      initialScope: "read",
    });
    const owner = bdd.user();
    const connector = await createStaticOAuthConnector(owner, provider);

    const started = await startAuthorization(owner, connector.id);
    const authorization = new URL(started.authorizationUrl);
    const callback =
      await connectors.completeCustomConnectorOAuth2CallbackResult(
        { state: stateOf(started.authorizationUrl), code: "consented-code" },
        { baseUrl: "https://api.okou.ai" },
      );
    const accounts = await connectors.listCustomConnectorAccounts(
      owner,
      connector.id,
    );

    expect(authorization.searchParams.get("redirect_uri")).toBe(APP_CALLBACK);
    expect(authorization.searchParams.get("state")).toMatch(/^[0-9a-f]{64}$/u);
    expect(callback.body).toMatchObject({
      status: "success",
      customConnectorId: connector.id,
    });
    expect(
      provider.tokenBodies.map((body) => {
        return body.get("redirect_uri");
      }),
    ).toStrictEqual([APP_CALLBACK]);
    expect(accounts).toHaveLength(1);
    expect(accounts[0]).toMatchObject({
      authMethod: "oauth",
      connectionStatus: "connected",
      externalId: null,
      externalUsername: null,
      externalEmail: null,
    });
  });

  it("cancels an authenticated attempt and withholds connector identity on invalid input", async () => {
    useHostedOrigins();
    const owner = bdd.user();
    const provider = mockCustomConnectorOAuth2Provider(context);
    const connector = await createStaticOAuthConnector(owner, provider);
    const started = await startAuthorization(owner, connector.id);
    const denied = await connectors.completeCustomConnectorOAuth2CallbackResult(
      {
        state: stateOf(started.authorizationUrl),
        error: "access_denied",
      },
    );
    expect(denied.body).toMatchObject({
      status: "error",
      message: "Connector authorization cancelled",
    });
    const invalid = await accept(
      oauthClient().callback({
        query: {
          state: "unverified",
          code: "code",
          customConnectorId: connector.id,
          responseMode: "json",
        },
      }),
      [200],
    );
    expect(invalid.body).toMatchObject({ status: "error" });
    expect(invalid.body.customConnectorId).toBeUndefined();
  });

  it("custom-connectors-oauth2-005 stores the verified OIDC identity of the grant", async () => {
    const provider = mockCustomConnectorOAuth2Provider(context, {
      initialScope: "read",
      identity: {
        subject: "verified-subject-1",
        tokenUsername: "token-name",
        tokenEmail: "token@example.test",
        userInfoUsername: "userinfo-name",
        userInfoEmail: "userinfo@example.test",
      },
    });
    const owner = bdd.user();
    const connector = await createStaticOAuthConnector(owner, provider, {
      clientId: "branded-oauth-client-id",
    });

    const started = await startAuthorization(owner, connector.id);
    const callback =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(started.authorizationUrl),
        code: `code-${randomUUID()}`,
      });
    const accounts = await connectors.listCustomConnectorAccounts(
      owner,
      connector.id,
    );

    expect(new URL(started.authorizationUrl).searchParams.get("scope")).toBe(
      "read",
    );
    expect(callback.body.status).toBe("success");
    expect(accounts).toHaveLength(1);
    expect(accounts[0]).toMatchObject({
      externalId: "verified-subject-1",
      externalUsername: "userinfo-name",
      externalEmail: "userinfo@example.test",
      oauthScopes: ["read"],
    });
  });

  it("custom-connectors-oauth2-006 forwards RFC 8707 resource on static OAuth code exchange and supports public PKCE clients", async () => {
    const provider = mockCustomConnectorOAuth2Provider(context, {
      initialScope: "mcp.read",
    });
    const owner = bdd.user();
    const resource = "https://mcp-static.example.test/mcp";
    const connector = await connectors.createCustomConnector(owner, {
      kind: "mcp",
      displayName: "Public MCP OAuth",
      endpoint: resource,
      transport: "streamable-http",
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
        clientId: "public-mcp-client",
        authorizationUrl: provider.authorizationUrl,
        tokenUrl: provider.tokenUrl,
        tokenEndpointAuthMethod: "none",
        pkceMethod: "S256",
        scopes: ["mcp.read"],
        authorizationParams: {
          resource,
          prompt: "consent",
        },
      },
    });

    const started = await startAuthorization(owner, connector.id);
    const authUrl = new URL(started.authorizationUrl);
    expect(authUrl.searchParams.get("resource")).toBe(resource);
    expect(authUrl.searchParams.get("code_challenge_method")).toBe("S256");

    const callback =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(started.authorizationUrl),
        code: `code-${randomUUID()}`,
      });
    expect(callback.body.status).toBe("success");
    expect(provider.authorizationHeaders).toStrictEqual([null]);
    expect(provider.tokenBodies).toHaveLength(1);
    const exchangeBody = provider.tokenBodies[0];
    expect(exchangeBody?.get("client_id")).toBe("public-mcp-client");
    expect(exchangeBody?.get("client_secret")).toBeNull();
    expect(exchangeBody?.get("code_verifier")).toBeTruthy();
    expect(exchangeBody?.get("resource")).toBe(resource);
    expect(exchangeBody?.get("prompt")).toBeNull();
  });

  it("custom-connectors-oauth2-007 accepts empty or null optional fields in token responses", async () => {
    const provider = mockCustomConnectorOAuth2Provider(context, {
      exchangeResponse: () => {
        return HttpResponse.json({
          access_token: "tolerant-access-token",
          refresh_token: "",
          id_token: "",
          token_type: null,
          expires_in: null,
          scope: "",
        });
      },
    });
    const owner = bdd.user();
    const connector = await createStaticOAuthConnector(owner, provider);
    const started = await startAuthorization(owner, connector.id);

    const callback =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(started.authorizationUrl),
        code: `code-${randomUUID()}`,
      });
    expect(callback.body.status).toBe("success");

    const accounts = await connectors.listCustomConnectorAccounts(
      owner,
      connector.id,
    );
    expect(accounts).toHaveLength(1);
    expect(accounts[0]).toMatchObject({
      connectionStatus: "connected",
      tokenExpiresAt: null,
      oauthScopes: ["read"],
    });
  });

  it.each([
    {
      label: "invalid_client",
      response: () => {
        return HttpResponse.json(
          {
            error: "invalid_client",
            error_description: "sensitive-provider-internal-detail",
          },
          { status: 401 },
        );
      },
      expected:
        "OAuth client authentication failed (invalid_client) - check client ID, client secret, and token endpoint authentication method",
    },
    {
      label: "invalid_request",
      response: () => {
        return HttpResponse.json(
          {
            error: "invalid_request",
            error_description: "sensitive-provider-internal-detail",
          },
          { status: 400 },
        );
      },
      expected:
        "OAuth token request was rejected (invalid_request) - check redirect URI, PKCE, and authorization parameters",
    },
    {
      label: "invalid expires_in",
      response: () => {
        return HttpResponse.json({
          access_token: "token",
          expires_in: -10,
        });
      },
      expected: "OAuth provider returned an invalid token expiry (expires_in)",
    },
    {
      label: "unrecognized HTTP error",
      response: () => {
        return new HttpResponse("sensitive-provider-internal-detail", {
          status: 500,
        });
      },
      expected:
        "OAuth provider rejected token exchange (HTTP 500) - please try again",
    },
  ])(
    "custom-connectors-oauth2-008 reports safe actionable callback errors for $label without leaking provider text",
    async ({ response, expected }) => {
      const provider = mockCustomConnectorOAuth2Provider(context, {
        exchangeResponse: response,
      });
      const owner = bdd.user();
      const connector = await createStaticOAuthConnector(owner, provider);
      const started = await startAuthorization(owner, connector.id);

      const callback =
        await connectors.completeCustomConnectorOAuth2CallbackResult({
          state: stateOf(started.authorizationUrl),
          code: `code-${randomUUID()}`,
        });
      expect(callback.body).toStrictEqual({
        status: "error",
        customConnectorId: connector.id,
        message: expected,
      });
      expect(JSON.stringify(callback.body)).not.toContain(
        "sensitive-provider-internal-detail",
      );
    },
  );

  it("custom-connectors-oauth2-009 reports safe callback errors for static OAuth transport and unsafe-URL failures", async () => {
    const owner = bdd.user();

    const transportProvider = mockCustomConnectorOAuth2Provider(context, {
      exchangeResponse: () => {
        return HttpResponse.error();
      },
    });
    const transportConnector = await createStaticOAuthConnector(
      owner,
      transportProvider,
    );
    const transportStarted = await startAuthorization(
      owner,
      transportConnector.id,
    );
    const transportCallback =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(transportStarted.authorizationUrl),
        code: `code-${randomUUID()}`,
      });
    expect(transportCallback.body).toStrictEqual({
      status: "error",
      customConnectorId: transportConnector.id,
      message:
        "Could not reach the OAuth provider token endpoint - please try again",
    });

    const unresolvableTokenUrl = `https://unresolvable-${randomUUID().slice(0, 8)}.example.invalid/token`;
    const unsafeConnector = await connectors.createCustomConnector(owner, {
      displayName: "Unresolvable Token Host",
      prefixTemplates: [`https://static-${randomUUID()}.example.test/`],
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
        clientId: "static-client-id",
        clientSecret: "static-client-secret",
        authorizationUrl: transportProvider.authorizationUrl,
        tokenUrl: unresolvableTokenUrl,
        tokenEndpointAuthMethod: "client_secret_post",
        pkceMethod: "S256",
        scopes: ["read"],
        authorizationParams: {},
      },
    });
    const unsafeStarted = await startAuthorization(owner, unsafeConnector.id);
    const unsafeCallback =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state: stateOf(unsafeStarted.authorizationUrl),
        code: `code-${randomUUID()}`,
      });
    expect(unsafeCallback.body).toStrictEqual({
      status: "error",
      customConnectorId: unsafeConnector.id,
      message:
        "OAuth provider token URL is not allowed or could not be resolved - check the token URL",
    });
  });
});
