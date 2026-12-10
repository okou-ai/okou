import { createHash } from "node:crypto";
import { HttpResponse, http } from "msw";
import { expect, it } from "vitest";
import { server } from "../../__tests__/test-server";
import {
  buildExpensifyAuthorizationUrl,
  exchangeExpensifyCode,
  refreshExpensifyToken,
} from "../expensify/oauth";

const client = { clientId: "test-client", clientSecret: "test-secret" };
const redirect = "https://example.com/callback";
const tokenUrl = "https://www.expensify.com/oauth/token";
const issued = {
  access_token: "access-1",
  refresh_token: "refresh-1",
  expires_in: 7200,
};

it("binds the partner authorization and exchange to the same callback and S256 verifier", async () => {
  const { url, codeVerifier } = buildExpensifyAuthorizationUrl(
    client.clientId,
    redirect,
    "state-1",
  );
  const authorize = new URL(url);
  expect(authorize.origin + authorize.pathname).toBe(
    "https://www.expensify.com/oauth/authorize",
  );
  expect(Object.fromEntries(authorize.searchParams)).toEqual({
    response_type: "code",
    client_id: client.clientId,
    scope: "integrations:api",
    redirect_uri: redirect,
    state: "state-1",
    code_challenge_method: "S256",
    code_challenge: createHash("sha256")
      .update(codeVerifier)
      .digest("base64url"),
  });
  server.use(
    http.post(tokenUrl, async ({ request }) => {
      expect(Object.fromEntries(await request.formData())).toEqual({
        grant_type: "authorization_code",
        code: "code-1",
        redirect_uri: redirect,
        client_id: client.clientId,
        client_secret: client.clientSecret,
        code_verifier: codeVerifier,
      });
      return HttpResponse.json(issued);
    }),
  );
  await expect(
    exchangeExpensifyCode(client, redirect, "code-1", codeVerifier),
  ).resolves.toEqual(issued);
});

it("returns the rotated tokens and rejects a refresh response missing the replacement", async () => {
  server.use(
    http.post(tokenUrl, async ({ request }) => {
      expect(Object.fromEntries(await request.formData())).toEqual({
        grant_type: "refresh_token",
        refresh_token: "refresh-0",
        client_id: client.clientId,
        client_secret: client.clientSecret,
      });
      return HttpResponse.json(issued);
    }),
  );
  const signal = new AbortController().signal;
  await expect(
    refreshExpensifyToken(client, "refresh-0", signal),
  ).resolves.toEqual(issued);
  server.use(
    http.post(tokenUrl, () => {
      return HttpResponse.json({ access_token: "access-2", expires_in: 7200 });
    }),
  );
  await expect(
    refreshExpensifyToken(client, "refresh-1", signal),
  ).rejects.toThrow("Invalid Expensify token response");
});

it.each(["authorization_code", "refresh_token"] as const)(
  "rejects a %s redirect without forwarding partner credentials",
  async (grantType) => {
    const untrustedTarget = "https://untrusted.example/collect-tokens";
    server.use(
      http.post(tokenUrl, () => {
        return HttpResponse.redirect(untrustedTarget, 307);
      }),
      http.post(untrustedTarget, () => {
        return HttpResponse.json(issued);
      }),
    );
    const result =
      grantType === "authorization_code"
        ? exchangeExpensifyCode(client, redirect, "code-1", "verifier-1")
        : refreshExpensifyToken(
            client,
            "refresh-0",
            new AbortController().signal,
          );

    await expect(result).rejects.toMatchObject({
      name: "OAuthProviderHttpError",
      status: 307,
    });
  },
);
