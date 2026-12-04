import { array, number, object, string } from "zod";

import {
  OAuthProviderHttpError,
  standardOAuthErrorCode,
  throwOAuthError,
} from "../../oauth/error";
import { ProviderResponseError } from "../../provider-error";

const VERCEL_RESOLVE_URL =
  "https://api.vercel.com/v1/integrations/configuration/resolve";
const VERCEL_TOKEN_URL = "https://api.vercel.com/v2/oauth/access_token";
const VERCEL_USER_URL = "https://api.vercel.com/v2/user";

interface VercelUserInfo {
  id: string;
  username: string | null;
  email: string | null;
}

interface VercelTokenResult {
  accessToken: string;
  installationId: string | null;
}

const installationIdSchema = string().startsWith("icfg_").min(6);
const installationTokenSchema = object({
  access_token: string().min(1),
  expires_in: number().int().positive().max(3600),
  installation_id: installationIdSchema,
  team_id: string().min(1).nullable(),
  scope: string().optional(),
});

/**
 * Build Vercel Integration OAuth authorization URL.
 */
export function buildVercelAuthorizationUrl(
  _clientId: string,
  _redirectUri: string,
  state: string,
): string {
  const slug = process.env.VERCEL_INTEGRATION_SLUG;
  if (!slug) {
    throw new Error("VERCEL_INTEGRATION_SLUG is not configured");
  }

  const params = new URLSearchParams({ state });

  return `https://vercel.com/integrations/${slug}/new?${params.toString()}`;
}

/**
 * Exchange authorization code for access token via Vercel Integration OAuth.
 */
export async function exchangeVercelCode(
  clientId: string,
  clientSecret: string,
  code: string,
  redirectUri: string,
): Promise<VercelTokenResult> {
  const response = await fetch(VERCEL_TOKEN_URL, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
    },
    body: new URLSearchParams({
      client_id: clientId,
      client_secret: clientSecret,
      code,
      redirect_uri: redirectUri,
    }),
  });

  if (!response.ok) {
    await throwOAuthError("Vercel", "exchange", response);
  }

  const data = object({
    access_token: string().optional(),
    token_type: string().optional(),
    installation_id: string().nullable().optional(),
    error: string().optional(),
    error_description: string().optional(),
  }).parse(await response.json());

  if (data.error) {
    throw new Error(data.error_description ?? data.error);
  }

  if (!data.access_token) {
    throw new Error("No access token in Vercel response");
  }

  return {
    accessToken: data.access_token,
    installationId: data.installation_id ?? null,
  };
}

export async function requestVercelInstallationToken(
  args: {
    readonly clientId: string;
    readonly clientSecret: string;
    readonly installationId: string | null;
  },
  signal?: AbortSignal,
): Promise<{
  accessToken: string;
  expiresIn: number;
  teamId: string | null;
  scope?: string;
}> {
  const installationId = installationIdSchema.safeParse(args.installationId);
  if (!installationId.success) {
    throw new ProviderResponseError(
      "Missing or invalid Vercel installation ID",
    );
  }

  const response = await fetch(VERCEL_TOKEN_URL, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
    },
    body: new URLSearchParams({
      client_id: args.clientId,
      client_secret: args.clientSecret,
      grant_type: "client_credentials",
      installation_id: installationId.data,
    }),
    redirect: "error",
    ...(signal ? { signal } : {}),
  });
  const payload: unknown = await response.json().catch(() => {
    signal?.throwIfAborted();
    return undefined;
  });
  if (!response.ok) {
    const failure = object({
      code: string().optional(),
      error: string().optional(),
    }).safeParse(payload);
    throw new OAuthProviderHttpError(
      `Vercel installation token request failed: ${response.status}`,
      response.status,
      standardOAuthErrorCode(failure.data?.code ?? failure.data?.error),
    );
  }

  const token = installationTokenSchema.safeParse(payload);
  if (!token.success || token.data.installation_id !== installationId.data) {
    throw new ProviderResponseError(
      "Invalid Vercel installation token response",
    );
  }
  return {
    accessToken: token.data.access_token,
    expiresIn: token.data.expires_in,
    teamId: token.data.team_id,
    ...(token.data.scope === undefined ? {} : { scope: token.data.scope }),
  };
}

export async function verifyVercelLegacyInstallation(
  args: {
    readonly clientId: string;
    readonly clientSecret: string;
    readonly legacyAccessToken: string;
  },
  signal: AbortSignal,
) {
  const response = await fetch(VERCEL_RESOLVE_URL, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${args.legacyAccessToken}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      client_id: args.clientId,
      client_secret: args.clientSecret,
    }),
    redirect: "error",
    signal,
  });
  if (!response.ok) {
    throw new OAuthProviderHttpError(
      `Vercel installation lookup failed: ${response.status}`,
      response.status,
    );
  }

  const resolved = object({ installationId: installationIdSchema }).safeParse(
    await response.json(),
  );
  if (!resolved.success) {
    throw new ProviderResponseError(
      "Invalid Vercel installation lookup response",
    );
  }
  const { installationId } = resolved.data;
  const token = await requestVercelInstallationToken(
    {
      clientId: args.clientId,
      clientSecret: args.clientSecret,
      installationId,
    },
    signal,
  );

  const url = new URL("https://api.vercel.com/v10/projects");
  url.searchParams.set("limit", "1");
  if (token.teamId !== null) {
    url.searchParams.set("teamId", token.teamId);
  }
  const verification = await fetch(url, {
    headers: { Authorization: `Bearer ${token.accessToken}` },
    redirect: "error",
    signal,
  });
  if (!verification.ok) {
    throw new OAuthProviderHttpError(
      `Vercel project read failed: ${verification.status}`,
      verification.status,
    );
  }
  const projects = object({
    projects: array(object({ id: string() })),
  }).safeParse(await verification.json());
  if (!projects.success) {
    throw new ProviderResponseError("Invalid Vercel project list response");
  }
  return { ...token, installationId };
}

export async function vercelLegacyTokenNeedsReconnect(
  accessToken: string,
  signal: AbortSignal,
): Promise<boolean> {
  const response = await fetch(VERCEL_USER_URL, {
    headers: { Authorization: `Bearer ${accessToken}` },
    redirect: "error",
    signal,
  });
  if (response.status !== 403) {
    await response.arrayBuffer();
    return response.status === 401;
  }
  const payload: unknown = await response.json().catch(() => {
    signal.throwIfAborted();
    return undefined;
  });
  return (
    object({ error: object({ code: string() }) }).safeParse(payload).data?.error
      .code === "invalid_token"
  );
}

/** Fetch the authenticated Vercel user's profile via the REST API. */
export async function fetchVercelUserInfo(
  accessToken: string,
): Promise<VercelUserInfo> {
  const response = await fetch(VERCEL_USER_URL, {
    headers: {
      Authorization: `Bearer ${accessToken}`,
    },
  });

  if (!response.ok) {
    throw new Error(`Vercel user info fetch failed: ${response.status}`);
  }

  const data = object({
    user: object({
      id: string(),
      username: string().nullable().optional(),
      email: string().nullable().optional(),
    }),
  }).parse(await response.json());

  return {
    id: data.user.id,
    username: data.user.username ?? null,
    email: data.user.email ?? null,
  };
}
