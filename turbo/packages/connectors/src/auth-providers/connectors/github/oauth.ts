import { number, object, string } from "zod";

import type { ConnectorAuthCodeGrantConfig } from "@okouai/connectors/connector-config";
import { OAuthOperationError, throwOAuthError } from "../../oauth/error";
import { effectiveOAuthScopes } from "../../oauth/scope";
import { ProviderResponseError } from "../../provider-error";
import { parseProviderTokenResponse } from "../../token-response";

const GITHUB_TOKEN_URL = "https://github.com/login/oauth/access_token";
const GITHUB_TOKEN_FAILURE = "GitHub authorization failed. Please start again.";
const tokenSchema = object({
  access_token: string().optional(),
  scope: string().optional(),
  error: string().optional(),
  error_description: string().optional(),
});

const GITHUB_AUTHORIZATION_URL = "https://github.com/login/oauth/authorize";

const GITHUB_API_BASE = "https://api.github.com";

// GitHub requires a User-Agent, and Workers do not supply one by default.
export const GITHUB_REST_HEADERS = Object.freeze({
  Accept: "application/vnd.github+json",
  "User-Agent": "Okou",
  "X-GitHub-Api-Version": "2022-11-28",
});

interface GitHubUserInfo {
  id: string;
  username: string;
  email: string | null;
}

/**
 * Build GitHub OAuth authorization URL
 */
export function buildGitHubAuthorizationUrl(
  authCodeGrant: ConnectorAuthCodeGrantConfig,
  clientId: string,
  redirectUri: string,
  state: string,
): string {
  const params = new URLSearchParams({
    client_id: clientId,
    redirect_uri: redirectUri,
    scope: authCodeGrant.scopes.join(" "),
    state,
  });

  return `${GITHUB_AUTHORIZATION_URL}?${params.toString()}`;
}

/**
 * Exchange authorization code for access token
 */
export async function exchangeGitHubCode(
  authCodeGrant: ConnectorAuthCodeGrantConfig,
  clientId: string,
  clientSecret: string,
  code: string,
  redirectUri?: string,
  codeVerifier?: string,
): Promise<{ accessToken: string; scopes: string[] }> {
  const body = new URLSearchParams({
    client_id: clientId,
    client_secret: clientSecret,
    code,
  });
  if (codeVerifier) {
    body.set("code_verifier", codeVerifier);
  }
  if (redirectUri) {
    body.set("redirect_uri", redirectUri);
  }

  let response: Response | undefined;
  try {
    response = await fetch(GITHUB_TOKEN_URL, {
      method: "POST",
      headers: {
        Accept: "application/json",
        "Content-Type": "application/x-www-form-urlencoded",
      },
      body,
    });

    if (!response.ok) {
      await throwOAuthError("GitHub", "exchange", response);
    }

    const data = await parseProviderTokenResponse(
      response,
      tokenSchema,
      GITHUB_TOKEN_FAILURE,
    );
    if (data.error || !data.access_token) {
      throw new ProviderResponseError(GITHUB_TOKEN_FAILURE, {
        stage: "token",
        reason: data.error ? "provider_error" : "missing_access_token",
      });
    }

    return {
      accessToken: data.access_token,
      scopes: effectiveOAuthScopes(data.scope, authCodeGrant.scopes, ","),
    };
  } catch (error) {
    throw new OAuthOperationError(error, "token_exchange", response?.status);
  }
}

/**
 * Fetch GitHub user info using access token
 */
export async function fetchGitHubUserInfo(
  accessToken: string,
): Promise<GitHubUserInfo> {
  let response: Response | undefined;
  try {
    response = await fetch(`${GITHUB_API_BASE}/user`, {
      headers: {
        ...GITHUB_REST_HEADERS,
        Authorization: `Bearer ${accessToken}`,
      },
    });

    if (!response.ok) {
      throw new Error(`GitHub user API failed: ${response.status}`);
    }

    const data = object({
      id: number(),
      login: string(),
      email: string().nullable(),
    }).parse(await response.json());

    return {
      id: String(data.id),
      username: data.login,
      email: data.email,
    };
  } catch (error) {
    throw new OAuthOperationError(error, "profile", response?.status);
  }
}

/**
 * Revoke GitHub OAuth app authorization grant.
 * Uses the grant revocation endpoint (not token) to force re-consent on next connect.
 * Ref: https://docs.github.com/en/rest/apps/oauth-applications#delete-an-app-authorization
 */
export async function revokeGitHubGrant(
  clientId: string,
  clientSecret: string,
  accessToken: string,
): Promise<void> {
  const response = await fetch(
    `${GITHUB_API_BASE}/applications/${clientId}/grant`,
    {
      method: "DELETE",
      headers: {
        ...GITHUB_REST_HEADERS,
        Authorization: `Basic ${btoa(`${clientId}:${clientSecret}`)}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ access_token: accessToken }),
    },
  );

  if (!response.ok) {
    throw new Error(`GitHub grant revocation failed: ${response.status}`);
  }
}
