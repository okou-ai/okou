import { createHash, randomBytes } from "node:crypto";
import { number, object, string } from "zod";
import { throwOAuthError } from "../../oauth/error";
import { parseProviderTokenResponse } from "../../token-response";

const tokenResponse = object({
  access_token: string().min(1),
  refresh_token: string().min(1),
  expires_in: number().int().positive(),
  scope: string().optional(),
});

interface PartnerClient {
  readonly clientId: string;
  readonly clientSecret: string;
}

export function buildExpensifyAuthorizationUrl(
  clientId: string,
  redirectUri: string,
  state: string,
) {
  const codeVerifier = randomBytes(32).toString("base64url");
  const url = new URL("https://www.expensify.com/oauth/authorize");
  url.search = new URLSearchParams({
    client_id: clientId,
    scope: "integrations:api",
    response_type: "code",
    redirect_uri: redirectUri,
    state,
    code_challenge_method: "S256",
    code_challenge: createHash("sha256")
      .update(codeVerifier)
      .digest("base64url"),
  }).toString();
  return { url: url.href, codeVerifier };
}

async function requestTokens(
  client: PartnerClient,
  grant: Record<string, string> & {
    grant_type: "authorization_code" | "refresh_token";
  },
  signal?: AbortSignal,
) {
  const response = await fetch("https://www.expensify.com/oauth/token", {
    method: "POST",
    // Workers supports manual redirects; reject the response without forwarding credentials.
    redirect: "manual",
    body: new URLSearchParams({
      ...grant,
      client_id: client.clientId,
      client_secret: client.clientSecret,
    }),
    signal,
  });
  if (!response.ok) {
    await throwOAuthError("Expensify", grant.grant_type, response);
  }
  return parseProviderTokenResponse(
    response,
    tokenResponse,
    "Invalid Expensify token response",
  );
}

export function exchangeExpensifyCode(
  client: PartnerClient,
  redirectUri: string,
  code: string,
  codeVerifier: string,
) {
  return requestTokens(client, {
    grant_type: "authorization_code",
    code,
    redirect_uri: redirectUri,
    code_verifier: codeVerifier,
  });
}

export function refreshExpensifyToken(
  client: PartnerClient,
  refreshToken: string,
  signal: AbortSignal,
) {
  return requestTokens(
    client,
    {
      grant_type: "refresh_token",
      refresh_token: refreshToken,
    },
    signal,
  );
}
