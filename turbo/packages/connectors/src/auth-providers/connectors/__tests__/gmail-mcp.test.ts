import type { ConnectorAuthMethodRuntimeConfig } from "../../../connector-config";
import { HttpResponse, http } from "msw";
import { expect, it } from "vitest";
import {
  buildConnectorAuthCodeAuthorizationUrlWithMethod,
  refreshConnectorAuthProviderAccessTokenWithMethod,
} from "../../connector-auth";
import { server } from "../../__tests__/test-server";

const selection = {
  connectorSlug: "google-gmail-mcp",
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
        "GOOGLE_GMAIL_MCP_ACCESS_TOKEN",
        "GOOGLE_GMAIL_MCP_REFRESH_TOKEN",
      ],
      variables: [],
      version: 1,
    },
    grant: {
      callbackOrigin: "web",
      kind: "auth-code",
      outputs: {
        accessToken: "$secrets.GOOGLE_GMAIL_MCP_ACCESS_TOKEN",
        refreshToken: "$secrets.GOOGLE_GMAIL_MCP_REFRESH_TOKEN",
      },
      scopes: ["https://www.googleapis.com/auth/gmail.modify"],
    },
    access: {
      envBindings: {
        GOOGLE_GMAIL_MCP_TOKEN: "$secrets.GOOGLE_GMAIL_MCP_ACCESS_TOKEN",
      },
      inputs: { refreshToken: "$secrets.GOOGLE_GMAIL_MCP_REFRESH_TOKEN" },
      kind: "refresh-token",
      outputs: {
        accessToken: "$secrets.GOOGLE_GMAIL_MCP_ACCESS_TOKEN",
        refreshToken: "$secrets.GOOGLE_GMAIL_MCP_REFRESH_TOKEN",
      },
      refreshableSecrets: ["GOOGLE_GMAIL_MCP_ACCESS_TOKEN"],
    },
    revoke: { kind: "none" },
  } satisfies ConnectorAuthMethodRuntimeConfig,
};

it("starts the registered Gmail MCP method with its own callback and identity scopes", async () => {
  const redirectUri =
    "https://app.okou.ai/connectors/google-gmail-mcp/callback";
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
  expect(url.searchParams.get("redirect_uri")).toBe(redirectUri);
  expect(url.searchParams.get("scope")).toBe(
    "https://www.googleapis.com/auth/gmail.modify openid email profile",
  );
  expect(url.searchParams.get("state")).toBe("test-state");
});

it("refreshes Gmail MCP through the managed Google provider", async () => {
  server.use(
    http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
      const body = new URLSearchParams(await request.text());
      expect(body.get("refresh_token")).toBe("test-refresh");
      return HttpResponse.json({
        access_token: "test-refreshed",
        expires_in: 3600,
        token_type: "Bearer",
      });
    }),
  );
  const result = await refreshConnectorAuthProviderAccessTokenWithMethod(
    { ...selection, inputs: { refreshToken: "test-refresh" } },
    new AbortController().signal,
  );
  expect(result).toMatchObject({ outputs: { accessToken: "test-refreshed" } });
});
