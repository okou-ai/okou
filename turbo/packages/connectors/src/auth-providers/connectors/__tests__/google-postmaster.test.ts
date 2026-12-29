import { HttpResponse, http } from "msw";
import { expect, it } from "vitest";
import { connectorAuthClientIdentity } from "../../../connector-auth-method";
import { server } from "../../__tests__/test-server";
import { googlePostmasterProvider } from "../google-postmaster/provider";
import { authCodeGrantFixture } from "./auth-code-grant-fixture";

const emailScope = "https://www.googleapis.com/auth/userinfo.email";
const scopes = [
  "https://www.googleapis.com/auth/postmaster.traffic.readonly",
  emailScope,
];
const authCodeGrant = authCodeGrantFixture(scopes);
const authClient = {
  clientRegistration: "static",
  clientType: "confidential",
  clientId: "test-client",
  clientSecret: "test-secret",
} as const;
const redirectUri = "https://example.com/callback";

it("authorizes read-only Postmaster traffic, identifies the account and refreshes offline access", async () => {
  const authorization = await googlePostmasterProvider.grant.buildAuthUrl({
    authCodeGrant,
    authClient: connectorAuthClientIdentity(authClient),
    redirectUri,
    state: "postmaster-state",
  });
  if (typeof authorization !== "string")
    throw new Error("Expected a Google authorization URL");
  const query = new URL(authorization).searchParams;
  expect(query.get("scope")?.split(" ")).toEqual(scopes);
  expect(query.get("access_type")).toBe("offline");
  server.use(
    http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
      const body = new URLSearchParams(await request.text());
      if (
        body.get("grant_type") === "refresh_token" &&
        body.get("refresh_token") === "test-refresh"
      ) {
        return HttpResponse.json({
          access_token: "test-fresh",
          expires_in: 3600,
        });
      }
      if (
        body.get("code") === "test-code" &&
        body.get("code_verifier") === "test-verifier" &&
        body.get("redirect_uri") === redirectUri
      ) {
        return HttpResponse.json({
          access_token: "test-access",
          refresh_token: "test-refresh",
          scope: scopes.join(" "),
        });
      }
      return new HttpResponse(null, { status: 400 });
    }),
    http.get("https://www.googleapis.com/oauth2/v2/userinfo", ({ request }) => {
      return request.headers.get("authorization") === "Bearer test-access"
        ? HttpResponse.json({
            id: "postmaster-account",
            email: "sender@example.com",
          })
        : new HttpResponse(null, { status: 401 });
    }),
  );
  const grant = await googlePostmasterProvider.grant.exchangeCode({
    authCodeGrant,
    authClient,
    redirectUri,
    code: "test-code",
    codeVerifier: "test-verifier",
  });
  expect(grant).toMatchObject({
    scopes,
    outputs: { accessToken: "test-access", refreshToken: "test-refresh" },
    userInfo: { id: "postmaster-account", email: "sender@example.com" },
  });
  const access = await googlePostmasterProvider.access.refresh(
    { authClient, inputs: { refreshToken: "test-refresh" } },
    new AbortController().signal,
  );
  expect(access).toEqual({
    outputs: { accessToken: "test-fresh" },
    expiresIn: 3600,
  });
});

it.each([
  {
    scope: emailScope,
    refreshToken: "test-refresh",
    error: "Grant read-only access to Google Postmaster Tools",
  },
  {
    scope: scopes.join(" "),
    refreshToken: undefined,
    error: "offline Google Postmaster Tools access",
  },
])(
  "rejects incomplete consent with scope $scope",
  async ({ scope, refreshToken, error }) => {
    server.use(
      http.post("https://oauth2.googleapis.com/token", () => {
        return HttpResponse.json({
          access_token: "test-access",
          refresh_token: refreshToken,
          scope,
        });
      }),
      http.get("https://www.googleapis.com/oauth2/v2/userinfo", () => {
        return HttpResponse.json({
          id: "postmaster-account",
          email: "sender@example.com",
        });
      }),
    );

    await expect(
      googlePostmasterProvider.grant.exchangeCode({
        authCodeGrant,
        authClient,
        redirectUri,
        code: "test-code",
      }),
    ).rejects.toThrow(error);
  },
);

it("rejects a refresh that explicitly drops Postmaster traffic access", async () => {
  server.use(
    http.post("https://oauth2.googleapis.com/token", () => {
      return HttpResponse.json({
        access_token: "test-limited",
        scope: emailScope,
      });
    }),
  );
  await expect(
    googlePostmasterProvider.access.refresh(
      { authClient, inputs: { refreshToken: "test-refresh" } },
      new AbortController().signal,
    ),
  ).rejects.toThrow("Grant read-only access to Google Postmaster Tools");
});
