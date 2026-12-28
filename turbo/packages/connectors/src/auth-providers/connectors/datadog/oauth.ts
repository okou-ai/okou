import { number, object, string, enum as zEnum } from "zod";

import type { ConnectorAuthCodeGrantConfig } from "@okouai/connectors/connector-config";
import { throwOAuthError } from "../../oauth/error";
import { effectiveOAuthScopes, reportedOAuthScopes } from "../../oauth/scope";

const AUTHORIZATION_URL = "https://app.datadoghq.com/oauth2/v1/authorize";
const datadogDomain = zEnum([
  "datadoghq.com",
  "us3.datadoghq.com",
  "us5.datadoghq.com",
  "datadoghq.eu",
  "ap1.datadoghq.com",
  "ap2.datadoghq.com",
  "uk1.datadoghq.com",
  "ddog-gov.com",
  "us2.ddog-gov.com",
]);

const tokenSchema = object({
  access_token: string().min(1),
  refresh_token: string().nullable().optional(),
  expires_in: number().positive().optional(),
  scope: string().optional(),
});

function base64Url(bytes: Uint8Array): string {
  return btoa(String.fromCharCode(...bytes))
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

function generateCodeVerifier(): string {
  const bytes = new Uint8Array(48);
  crypto.getRandomValues(bytes);
  return base64Url(bytes);
}

async function codeChallenge(codeVerifier: string): Promise<string> {
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(codeVerifier),
  );
  return base64Url(new Uint8Array(digest));
}

function parseDomain(domain: string) {
  const parsed = datadogDomain.safeParse(domain);
  if (!parsed.success) {
    throw new Error("Unsupported Datadog domain");
  }
  return parsed.data;
}

export function parseDatadogCallback(query: { readonly domain?: string }) {
  if (!query.domain) {
    throw new Error("Datadog domain missing from OAuth callback");
  }
  return { domain: parseDomain(query.domain) };
}

export async function buildDatadogAuthorizationUrl(
  _grant: ConnectorAuthCodeGrantConfig,
  clientId: string,
  redirectUri: string,
  state: string,
) {
  const codeVerifier = generateCodeVerifier();
  const params = new URLSearchParams({
    redirect_uri: redirectUri,
    client_id: clientId,
    response_type: "code",
    state,
    code_challenge: await codeChallenge(codeVerifier),
    code_challenge_method: "S256",
  });
  return { url: `${AUTHORIZATION_URL}?${params.toString()}`, codeVerifier };
}

async function requestToken(
  args: {
    readonly domain: ReturnType<typeof parseDomain>;
    readonly body: URLSearchParams;
    readonly operation: "exchange" | "refresh";
  },
  signal?: AbortSignal,
) {
  const response = await fetch(`https://api.${args.domain}/oauth2/v1/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: args.body,
    signal,
  });
  if (!response.ok) {
    await throwOAuthError("Datadog", args.operation, response);
  }
  return tokenSchema.parse(await response.json());
}

export async function exchangeDatadogCode(args: {
  readonly grant: ConnectorAuthCodeGrantConfig;
  readonly clientId: string;
  readonly clientSecret: string;
  readonly code: string;
  readonly redirectUri: string;
  readonly codeVerifier: string | undefined;
  readonly oauthContext: ReturnType<typeof parseDatadogCallback>;
}) {
  if (!args.codeVerifier) {
    throw new Error("Datadog requires a PKCE code verifier");
  }
  const { domain } = args.oauthContext;
  const token = await requestToken({
    domain,
    operation: "exchange",
    body: new URLSearchParams({
      grant_type: "authorization_code",
      client_id: args.clientId,
      client_secret: args.clientSecret,
      redirect_uri: args.redirectUri,
      code_verifier: args.codeVerifier,
      code: args.code,
    }),
  });
  return {
    accessToken: token.access_token,
    refreshToken: token.refresh_token ?? null,
    expiresIn: token.expires_in,
    scopes: effectiveOAuthScopes(token.scope, args.grant.scopes, " "),
    domain,
  };
}

export async function refreshDatadogToken(
  args: {
    readonly clientId: string;
    readonly clientSecret: string;
    readonly refreshToken: string;
    readonly domain: string;
  },
  signal: AbortSignal,
) {
  const token = await requestToken(
    {
      domain: parseDomain(args.domain),
      operation: "refresh",
      body: new URLSearchParams({
        grant_type: "refresh_token",
        client_id: args.clientId,
        client_secret: args.clientSecret,
        refresh_token: args.refreshToken,
      }),
    },
    signal,
  );
  return {
    accessToken: token.access_token,
    refreshToken: token.refresh_token ?? null,
    expiresIn: token.expires_in,
    scopes: reportedOAuthScopes(token.scope, " "),
  };
}
