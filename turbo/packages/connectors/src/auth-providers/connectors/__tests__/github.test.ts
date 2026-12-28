import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";

import { server } from "../../__tests__/test-server";
import { oauthFailureDiagnostics } from "../../oauth/error";
import { githubProvider } from "../github/provider";
import { authCodeGrantFixture } from "./auth-code-grant-fixture";

const TOKEN_URL = "https://github.com/login/oauth/access_token";
const PROFILE_URL = "https://api.github.com/user";
const PRIVATE_VALUE = "private-github-oauth-canary";
const TOKEN = { access_token: PRIVATE_VALUE, scope: "read:user,repo" };

function exchange() {
  return githubProvider.grant.exchangeCode({
    authCodeGrant: authCodeGrantFixture(["read:user", "repo"]),
    authClient: {
      clientRegistration: "static",
      clientType: "confidential",
      clientId: "github-client",
      clientSecret: PRIVATE_VALUE,
    },
    code: PRIVATE_VALUE,
    state: PRIVATE_VALUE,
    redirectUri: `https://app.example.com/callback?private=${PRIVATE_VALUE}`,
  });
}

describe("GitHub OAuth", () => {
  it("exchanges the code and loads the account with its granted scopes", async () => {
    server.use(
      http.post(TOKEN_URL, () => {
        return HttpResponse.json(TOKEN);
      }),
      http.get(PROFILE_URL, ({ request }) => {
        if (request.headers.get("user-agent") !== "Okou") {
          return new HttpResponse(null, { status: 403 });
        }
        return HttpResponse.json({
          id: 123,
          login: "octocat",
          email: "octocat@example.com",
        });
      }),
    );

    await expect(exchange()).resolves.toEqual({
      outputs: { accessToken: PRIVATE_VALUE },
      scopes: ["read:user", "repo"],
      userInfo: {
        id: "123",
        username: "octocat",
        email: "octocat@example.com",
      },
    });
  });

  it.each([
    {
      scenario: "provider rejection",
      response: HttpResponse.json({
        error: "bad_verification_code",
        error_description: PRIVATE_VALUE,
      }),
      reason: "provider_error",
    },
    {
      scenario: "error alongside a token",
      response: HttpResponse.json({ ...TOKEN, error: PRIVATE_VALUE }),
      reason: "provider_error",
    },
    {
      scenario: "malformed JSON",
      response: new HttpResponse(PRIVATE_VALUE),
      reason: "invalid_json",
    },
    {
      scenario: "invalid token type",
      response: HttpResponse.json({ access_token: [PRIVATE_VALUE] }),
      reason: "invalid_schema",
    },
    {
      scenario: "missing token",
      response: HttpResponse.json({ private: PRIVATE_VALUE }),
      reason: "missing_access_token",
    },
    {
      scenario: "empty token",
      response: HttpResponse.json({ access_token: "" }),
      reason: "missing_access_token",
    },
  ])(
    "safely classifies HTTP 200 with $scenario",
    async ({ response, reason }) => {
      server.use(
        http.post(TOKEN_URL, () => {
          return response;
        }),
      );
      const error: unknown = await exchange().catch((failure: unknown) => {
        return failure;
      });
      const recorded = oauthFailureDiagnostics(error);
      expect(recorded).toMatchObject({
        oauthOperation: "token_exchange",
        providerResponse: "received",
        httpStatus: 200,
        failureKind: "provider_response",
        responseStage: "token",
        responseReason: reason,
      });
      expect(JSON.stringify(recorded)).not.toContain(PRIVATE_VALUE);
      expect(String(error)).not.toContain(PRIVATE_VALUE);
    },
  );

  it.each([
    {
      scenario: "token transport failure",
      operation: "token_exchange",
      response: () => {
        return HttpResponse.error();
      },
      diagnostics: {
        failureKind: "unexpected",
        exceptionClass: "TypeError",
        providerResponse: "not_received",
      },
    },
    {
      scenario: "token HTTP rejection",
      operation: "token_exchange",
      response: () => {
        return HttpResponse.json(
          { error: "invalid_grant", error_description: PRIVATE_VALUE },
          { status: 400 },
        );
      },
      diagnostics: {
        failureKind: "oauth_http",
        oauthError: "invalid_grant",
        httpStatus: 400,
        providerResponse: "received",
      },
    },
    {
      scenario: "HTML 522 during token exchange",
      operation: "token_exchange",
      response: () => {
        return HttpResponse.html(`<p>${PRIVATE_VALUE}</p>`, { status: 522 });
      },
      diagnostics: {
        failureKind: "oauth_http",
        httpStatus: 522,
        providerResponse: "received",
      },
    },
    {
      scenario: "profile transport failure after a successful token exchange",
      operation: "profile",
      response: () => {
        return HttpResponse.error();
      },
      diagnostics: {
        failureKind: "unexpected",
        exceptionClass: "TypeError",
        providerResponse: "not_received",
      },
    },
    {
      scenario: "profile HTTP rejection",
      operation: "profile",
      response: () => {
        return HttpResponse.json({ message: PRIVATE_VALUE }, { status: 403 });
      },
      diagnostics: {
        failureKind: "unexpected",
        exceptionClass: "Error",
        httpStatus: 403,
        providerResponse: "received",
      },
    },
    {
      scenario: "malformed profile JSON",
      operation: "profile",
      response: () => {
        return new HttpResponse(PRIVATE_VALUE);
      },
      diagnostics: {
        failureKind: "unexpected",
        exceptionClass: "SyntaxError",
        httpStatus: 200,
        providerResponse: "received",
      },
    },
    {
      scenario: "invalid profile fields",
      operation: "profile",
      response: () => {
        return HttpResponse.json({ id: PRIVATE_VALUE });
      },
      diagnostics: {
        failureKind: "unexpected",
        exceptionClass: "ZodError",
        httpStatus: 200,
        providerResponse: "received",
      },
    },
  ])(
    "safely attributes $scenario",
    async ({ operation, response, diagnostics }) => {
      const requests: string[] = [];
      server.use(
        http.post(TOKEN_URL, () => {
          requests.push("token");
          return operation === "token_exchange"
            ? response()
            : HttpResponse.json(TOKEN);
        }),
        http.get(PROFILE_URL, () => {
          requests.push("profile");
          return response();
        }),
      );

      const error: unknown = await exchange().catch((failure: unknown) => {
        return failure;
      });
      const recorded = oauthFailureDiagnostics(error);
      expect(recorded).toMatchObject({
        ...diagnostics,
        oauthOperation: operation,
      });
      expect(requests).toStrictEqual(
        operation === "token_exchange" ? ["token"] : ["token", "profile"],
      );
      expect(JSON.stringify(recorded)).not.toContain(PRIVATE_VALUE);
    },
  );
});
