import { number, object, string } from "zod";

import type { ConnectorAuthCodeGrantConfig } from "@okouai/connectors/connector-config";
import { throwOAuthError } from "../../oauth/error";

const META_ADS_TOKEN_URL =
  "https://graph.facebook.com/v22.0/oauth/access_token";

const META_ADS_AUTHORIZATION_URL =
  "https://www.facebook.com/v22.0/dialog/oauth";

const META_USER_URL = "https://graph.facebook.com/v22.0/me";

interface MetaAdsUserInfo {
  id: string;
  username: string | null;
  email: string | null;
}

interface MetaAdsTokenResult {
  accessToken: string;
  expiresIn?: number;
  scopes: string[];
  userInfo: MetaAdsUserInfo;
}

/**
 * Build Meta Ads OAuth authorization URL.
 * Uses Facebook Login OAuth flow with ads_management scopes.
 */
export function buildMetaAdsAuthorizationUrl(
  authCodeGrant: ConnectorAuthCodeGrantConfig,
  clientId: string,
  redirectUri: string,
  state: string,
): string {
  const params = new URLSearchParams({
    client_id: clientId,
    redirect_uri: redirectUri,
    state,
    response_type: "code",
    scope: authCodeGrant.scopes.join(","),
  });

  return `${META_ADS_AUTHORIZATION_URL}?${params.toString()}`;
}

/**
 * Exchange authorization code for access token.
 * Meta returns a short-lived token; we exchange it for a long-lived token.
 */
export async function exchangeMetaAdsCode(
  authCodeGrant: ConnectorAuthCodeGrantConfig,
  clientId: string,
  clientSecret: string,
  code: string,
  redirectUri: string,
): Promise<MetaAdsTokenResult> {
  // Step 1: Exchange code for short-lived token
  const response = await fetch(META_ADS_TOKEN_URL, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
    },
    body: new URLSearchParams({
      client_id: clientId,
      client_secret: clientSecret,
      redirect_uri: redirectUri,
      code,
    }),
  });

  if (!response.ok) {
    await throwOAuthError("Meta Ads", "exchange", response);
  }

  const data = object({
    access_token: string().optional(),
    token_type: string().optional(),
    expires_in: number().optional(),
    error: object({
      message: string().optional(),
      type: string().optional(),
      code: number().optional(),
    }).optional(),
  }).parse(await response.json());

  if (data.error) {
    throw new Error(data.error.message ?? "Meta Ads OAuth error");
  }

  if (!data.access_token) {
    throw new Error("No access token in Meta Ads response");
  }

  // Step 2: Exchange short-lived token for long-lived token
  const longLivedToken = await exchangeForLongLivedToken(
    clientId,
    clientSecret,
    data.access_token,
  );

  const userInfo = await fetchMetaAdsUserInfo(longLivedToken.accessToken);

  return {
    accessToken: longLivedToken.accessToken,
    expiresIn: longLivedToken.expiresIn,
    scopes: authCodeGrant.scopes,
    userInfo,
  };
}

/**
 * Exchange a short-lived token for a long-lived token (~60 days).
 * Meta does not use refresh tokens; instead, long-lived tokens can be
 * refreshed by calling this endpoint again before expiry.
 */
async function exchangeForLongLivedToken(
  clientId: string,
  clientSecret: string,
  token: string,
  signal?: AbortSignal,
): Promise<{ accessToken: string; expiresIn?: number }> {
  const response = await fetch(META_ADS_TOKEN_URL, {
    signal,
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
    },
    body: new URLSearchParams({
      grant_type: "fb_exchange_token",
      client_id: clientId,
      client_secret: clientSecret,
      fb_exchange_token: token,
    }),
  });

  if (!response.ok) {
    await throwOAuthError("Meta Ads", "long-lived token exchange", response);
  }

  const data = object({
    access_token: string().optional(),
    token_type: string().optional(),
    expires_in: number().optional(),
    error: object({
      message: string().optional(),
    }).optional(),
  }).parse(await response.json());

  if (data.error) {
    throw new Error(
      data.error.message ?? "Meta Ads long-lived token exchange error",
    );
  }

  if (!data.access_token) {
    throw new Error("No access token in Meta Ads long-lived token response");
  }

  return {
    accessToken: data.access_token,
    expiresIn: data.expires_in,
  };
}

export async function refreshMetaAdsLongLivedToken(
  clientId: string,
  clientSecret: string,
  accessToken: string,
  signal: AbortSignal,
): Promise<{ accessToken: string; expiresIn?: number }> {
  return exchangeForLongLivedToken(clientId, clientSecret, accessToken, signal);
}

/**
 * Fetch user info from Meta Graph API.
 */
async function fetchMetaAdsUserInfo(
  accessToken: string,
): Promise<MetaAdsUserInfo> {
  const params = new URLSearchParams({ fields: "id,name,email" });
  const response = await fetch(`${META_USER_URL}?${params.toString()}`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });

  if (!response.ok) {
    throw new Error(`Meta Ads user info fetch failed: ${response.status}`);
  }

  const data = object({
    id: string().optional(),
    name: string().nullable().optional(),
    email: string().nullable().optional(),
  }).parse(await response.json());

  if (!data.id) {
    throw new Error("No user id in Meta Ads user info response");
  }

  return {
    id: data.id,
    username: data.name ?? null,
    email: data.email ?? null,
  };
}

/**
 * Get the primary secret name for Meta Ads connector (the access token).
 */
export function getMetaAdsSecretName(): string {
  return "META_ADS_ACCESS_TOKEN";
}
