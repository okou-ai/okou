import { createHash } from "node:crypto";
import { HttpResponse, http } from "msw";
import { expect, it } from "vitest";
import { server } from "../../__tests__/test-server";
import { xAdsMcpProvider } from "../x-ads-mcp/provider";
import { authCodeGrantFixture } from "./auth-code-grant-fixture";

const client = {
  clientRegistration: "static",
  clientType: "confidential",
  clientId: "x-ads-client",
  clientSecret: "x-ads-secret",
} as const;
const redirectUri = "https://app.okou.ai/connectors/x-ads-mcp/callback";
const scopes = ["ads.read", "ads.write", "media", "offline.access"];
const authCodeGrant = authCodeGrantFixture(scopes, "web");
const tokenUrl = "https://api.x.com/2/oauth2/token";

it("builds a PKCE S256 authorization URL and exchanges tokens without calling /2/users/me", async () => {
  const state = "x-ads-state-1";
  const url = await xAdsMcpProvider.grant.buildAuthUrl({
    authClient: client,
    authCodeGrant,
    redirectUri,
    state,
  });

  const authorize = new URL(typeof url === "string" ? url : url.url);
  expect(authorize.origin + authorize.pathname).toBe(
    "https://x.com/i/oauth2/authorize",
  );
  const expectedVerifier = createHash("sha256")
    .update(`${state}:x-pkce-verifier`)
    .digest("base64url");
  const expectedChallenge = createHash("sha256")
    .update(expectedVerifier)
    .digest("base64url");
  expect(Object.fromEntries(authorize.searchParams)).toEqual({
    client_id: client.clientId,
    redirect_uri: redirectUri,
    response_type: "code",
    scope: scopes.join(" "),
    state,
    code_challenge: expectedChallenge,
    code_challenge_method: "S256",
  });

  let usersMeCalled = false;
  server.use(
    http.post(tokenUrl, async ({ request }) => {
      expect(request.headers.get("authorization")).toBe(
        `Basic ${Buffer.from(`${client.clientId}:${client.clientSecret}`).toString("base64")}`,
      );
      expect(
        Object.fromEntries(new URLSearchParams(await request.text())),
      ).toEqual({
        code: "auth-code-1",
        code_verifier: expectedVerifier,
        redirect_uri: redirectUri,
        grant_type: "authorization_code",
      });
      return HttpResponse.json({
        access_token: "x-ads-access-1",
        refresh_token: "x-ads-refresh-1",
        expires_in: 7200,
        scope: "ads.read ads.write offline.access",
      });
    }),
    http.get("https://api.x.com/2/users/me", () => {
      usersMeCalled = true;
      return HttpResponse.json({ status: 403 }, { status: 403 });
    }),
  );

  const result = await xAdsMcpProvider.grant.exchangeCode({
    authClient: client,
    authCodeGrant,
    code: "auth-code-1",
    redirectUri,
    state,
  });

  expect(usersMeCalled).toBe(false);
  expect(result).toEqual({
    outputs: {
      accessToken: "x-ads-access-1",
      refreshToken: "x-ads-refresh-1",
    },
    expiresIn: 7200,
    scopes: ["ads.read", "ads.write", "offline.access"],
    userInfo: null,
  });
});

it("refreshes rotating X Ads tokens with Basic auth", async () => {
  server.use(
    http.post(tokenUrl, async ({ request }) => {
      expect(request.headers.get("authorization")).toBe(
        `Basic ${Buffer.from(`${client.clientId}:${client.clientSecret}`).toString("base64")}`,
      );
      expect(
        Object.fromEntries(new URLSearchParams(await request.text())),
      ).toEqual({
        grant_type: "refresh_token",
        refresh_token: "x-ads-refresh-1",
      });
      return HttpResponse.json({
        access_token: "x-ads-access-2",
        refresh_token: "x-ads-refresh-2",
        expires_in: 7200,
        scope: "ads.read ads.write offline.access",
      });
    }),
  );

  const refreshed = await xAdsMcpProvider.access.refresh(
    {
      authClient: client,
      inputs: { refreshToken: "x-ads-refresh-1" },
    },
    new AbortController().signal,
  );

  expect(refreshed).toEqual({
    outputs: {
      accessToken: "x-ads-access-2",
      refreshToken: "x-ads-refresh-2",
    },
    expiresIn: 7200,
    scopes: ["ads.read", "ads.write", "offline.access"],
  });
});
