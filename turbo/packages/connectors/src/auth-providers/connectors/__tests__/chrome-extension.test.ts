import { HttpResponse, http } from "msw";
import { expect, it } from "vitest";
import type { ConnectorAuthMethodRuntimeConfig } from "../../../connector-config";
import {
  buildConnectorAuthCodeAuthorizationUrlWithMethod,
  exchangeConnectorAuthCodeWithMethod,
  refreshConnectorAuthProviderAccessTokenWithMethod,
} from "../../connector-auth";
import { server } from "../../__tests__/test-server";

const webStore = "https://www.googleapis.com/auth/chromewebstore";
const email = "https://www.googleapis.com/auth/userinfo.email";
const tokenUrl = "https://oauth2.googleapis.com/token";
const redirectUri = "https://app.okou.ai/connectors/chrome-extension/callback";
const outputs = {
  accessToken: "$secrets.CHROME_EXTENSION_ACCESS_TOKEN",
  refreshToken: "$secrets.CHROME_EXTENSION_REFRESH_TOKEN",
} as const;
const selection = {
  connectorSlug: "chrome-extension",
  authMethodId: "oauth",
  authClient: {
    clientRegistration: "static",
    clientType: "confidential",
    clientId: "test-client",
    clientSecret: "test-secret",
  } as const,
  method: {
    client: {
      clientIdEnv: "GOOGLE_OAUTH_CLIENT_ID",
      clientRegistration: "static",
      clientSecretEnv: "GOOGLE_OAUTH_CLIENT_SECRET",
      clientType: "confidential",
    },
    storage: {
      secrets: [
        "CHROME_EXTENSION_ACCESS_TOKEN",
        "CHROME_EXTENSION_REFRESH_TOKEN",
      ],
      variables: [],
      version: 1,
    },
    grant: {
      callbackOrigin: "web",
      kind: "auth-code",
      outputs,
      scopes: [webStore, email],
    },
    access: {
      envBindings: { CHROME_EXTENSION_TOKEN: outputs.accessToken },
      inputs: { refreshToken: outputs.refreshToken },
      kind: "refresh-token",
      outputs,
      refreshableSecrets: ["CHROME_EXTENSION_ACCESS_TOKEN"],
    },
    revoke: { kind: "none" },
  } satisfies ConnectorAuthMethodRuntimeConfig,
};

async function exchange(authorizationUrl: string | null) {
  return exchangeConnectorAuthCodeWithMethod({
    ...selection,
    authorizationUrl,
    redirectUri,
    state: "test-state",
    code: "test-code",
    codeVerifier: undefined,
    oauthContext: undefined,
  });
}

const userInfo = http.get(
  "https://www.googleapis.com/oauth2/v2/userinfo",
  ({ request }) => {
    return request.headers.get("authorization") === "Bearer test-access"
      ? HttpResponse.json({
          id: "publisher-account",
          email: "publisher@example.com",
        })
      : new HttpResponse(null, { status: 401 });
  },
);

it("requests only Web Store and email access and refreshes through the shared Google client", async () => {
  const url = new URL(
    String(
      await buildConnectorAuthCodeAuthorizationUrlWithMethod({
        ...selection,
        redirectUri,
        state: "test-state",
      }),
    ),
  );
  expect(url.origin).toBe("https://accounts.google.com");
  expect(url.searchParams.get("include_granted_scopes")).not.toBe("true");
  expect(Object.fromEntries(url.searchParams)).toMatchObject({
    client_id: "test-client",
    redirect_uri: redirectUri,
    scope: webStore + " " + email,
    access_type: "offline",
    prompt: "consent",
    response_type: "code",
    state: "test-state",
  });

  server.use(
    http.post(tokenUrl, async ({ request }) => {
      const body = new URLSearchParams(await request.text());
      if (
        body.get("client_id") !== selection.authClient.clientId ||
        body.get("client_secret") !== selection.authClient.clientSecret
      ) {
        return new HttpResponse(null, { status: 401 });
      }
      if (
        body.get("grant_type") === "authorization_code" &&
        body.get("code") === "test-code" &&
        body.get("redirect_uri") === redirectUri
      ) {
        return HttpResponse.json({
          access_token: "test-access",
          refresh_token: "test-refresh",
          scope: webStore + " " + email,
          expires_in: 3600,
        });
      }
      if (
        body.get("grant_type") === "refresh_token" &&
        body.get("refresh_token") === "test-refresh"
      ) {
        return HttpResponse.json({
          access_token: "test-fresh",
          expires_in: 3600,
        });
      }
      return new HttpResponse(null, { status: 400 });
    }),
    userInfo,
  );
  const grant = await exchange(url.toString());
  expect(grant).toMatchObject({
    outputs: { accessToken: "test-access", refreshToken: "test-refresh" },
    expiresIn: 3600,
    scopes: [webStore, email],
    userInfo: { id: "publisher-account", email: "publisher@example.com" },
  });
  const refreshed = await refreshConnectorAuthProviderAccessTokenWithMethod(
    { ...selection, inputs: { refreshToken: "test-refresh" } },
    new AbortController().signal,
  );
  expect(refreshed).toEqual({
    outputs: { accessToken: "test-fresh" },
    expiresIn: 3600,
  });
});

it.each([
  {
    scope: email,
    refreshToken: "test-refresh",
    error: "Grant Chrome Web Store access",
  },
  {
    scope: webStore + ".readonly " + email,
    refreshToken: "test-refresh",
    error: "Grant Chrome Web Store access",
  },
  {
    scope: webStore + " " + email,
    refreshToken: null,
    error: "offline Chrome Web Store access",
  },
])(
  "rejects an incomplete grant with scope $scope",
  async ({ scope, refreshToken, error }) => {
    server.use(
      http.post(tokenUrl, () => {
        return HttpResponse.json({
          access_token: "test-access",
          refresh_token: refreshToken,
          scope,
        });
      }),
      userInfo,
    );
    await expect(exchange(null)).rejects.toThrow(error);
  },
);

it("rejects a refresh that explicitly drops publishing access", async () => {
  server.use(
    http.post(tokenUrl, () => {
      return HttpResponse.json({
        access_token: "test-limited",
        scope: webStore + ".readonly",
      });
    }),
  );
  await expect(
    refreshConnectorAuthProviderAccessTokenWithMethod(
      { ...selection, inputs: { refreshToken: "test-refresh" } },
      new AbortController().signal,
    ),
  ).rejects.toThrow("Grant Chrome Web Store access");
});
