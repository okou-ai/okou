import { number, object, string, union } from "zod";
import { throwOAuthError } from "../../oauth/error";
import { reportedOAuthScopes } from "../../oauth/scope";

const CHATGPT_OAUTH_ISSUER = "https://auth.openai.com";

const CHATGPT_OAUTH_TOKEN_URL = `${CHATGPT_OAUTH_ISSUER}/oauth/token`;
const MAX_UPSTREAM_CODE_LENGTH = 64;
const VALIDATION_REFUSAL_PATTERN =
  /could not validate your (?:refresh )?token\b/i;

export type ChatgptRefreshErrorCode =
  | "refresh_token_expired"
  | "refresh_token_reused"
  | "refresh_token_invalidated"
  | "invalid_grant"
  | "refresh_token_other";

export function isTerminalChatgptRefreshErrorCode(
  errorCode: string | null | undefined,
): errorCode is
  | "refresh_token_expired"
  | "refresh_token_reused"
  | "refresh_token_invalidated"
  | "invalid_grant" {
  return (
    errorCode === "refresh_token_expired" ||
    errorCode === "refresh_token_reused" ||
    errorCode === "refresh_token_invalidated" ||
    errorCode === "invalid_grant"
  );
}

/**
 * Typed error for refresh-token failures so the firewall pipeline can
 * distinguish stale-token cases (must re-auth) from transient HTTP errors
 * (retry next time).
 */
export interface ChatgptRefreshError extends Error {
  readonly name: "ChatgptRefreshError";
  readonly code: ChatgptRefreshErrorCode;
  readonly upstreamCode: string | null;
}

function createChatgptRefreshError(
  code: ChatgptRefreshErrorCode,
  upstreamCode: string | null,
  message: string,
): ChatgptRefreshError {
  const err = new Error(message);
  err.name = "ChatgptRefreshError";
  Object.assign(err, { code, upstreamCode });
  return err as ChatgptRefreshError;
}

export function isChatgptRefreshError(
  value: unknown,
): value is ChatgptRefreshError {
  return (
    value instanceof Error &&
    value.name === "ChatgptRefreshError" &&
    typeof (value as { code?: unknown }).code === "string"
  );
}

interface ChatgptRefreshResult {
  accessToken: string;
  refreshToken: string | null;
  expiresIn?: number;
  scopes: string[] | null;
}

const refreshResponseSchema = object({
  id_token: string().optional(),
  access_token: string().optional(),
  refresh_token: string().nullable().optional(),
  expires_in: number().optional(),
  scope: string().optional(),
});

const refreshErrorBodySchema = object({
  error: union([
    string(),
    object({
      code: string().nullish(),
      message: string().optional(),
    }),
  ]).optional(),
  error_description: string().optional(),
});

function sanitizeUpstreamCode(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  if (!trimmed) {
    return null;
  }
  return trimmed.length > MAX_UPSTREAM_CODE_LENGTH
    ? trimmed.slice(0, MAX_UPSTREAM_CODE_LENGTH)
    : trimmed;
}

function classifyChatgptRefreshErrorCode(
  upstreamCode: string | null,
  message: string | undefined,
): ChatgptRefreshErrorCode {
  if (isTerminalChatgptRefreshErrorCode(upstreamCode)) {
    return upstreamCode;
  }
  if (upstreamCode === "token_expired") {
    return "refresh_token_expired";
  }
  if (
    upstreamCode === "refresh_token_invalid" ||
    (message !== undefined && VALIDATION_REFUSAL_PATTERN.test(message))
  ) {
    return "refresh_token_invalidated";
  }
  return "refresh_token_other";
}

/**
 * Refresh a ChatGPT access token. Refresh tokens rotate on each call -
 * the new refresh_token (when present) is returned and must be persisted by
 * the caller. 401 responses are classified into ChatgptRefreshError codes
 * so the firewall pipeline can distinguish stale-token from transient errors.
 */
export async function refreshChatgptToken(
  clientId: string,
  refreshToken: string,
  signal: AbortSignal,
): Promise<ChatgptRefreshResult> {
  const response = await fetch(CHATGPT_OAUTH_TOKEN_URL, {
    signal,
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      client_id: clientId,
      grant_type: "refresh_token",
      refresh_token: refreshToken,
    }),
  });

  if (response.status === 401) {
    const body = await response.text();
    let code: ChatgptRefreshErrorCode = "refresh_token_other";
    let upstreamCode: string | null = null;
    let message = body;
    try {
      const parsed = refreshErrorBodySchema.parse(JSON.parse(body));
      let parsedMessage: string | undefined;
      if (typeof parsed.error === "string") {
        upstreamCode = sanitizeUpstreamCode(parsed.error);
        parsedMessage = parsed.error_description ?? parsed.error;
      } else if (parsed.error) {
        upstreamCode = sanitizeUpstreamCode(parsed.error.code);
        parsedMessage = parsed.error.message;
      }
      code = classifyChatgptRefreshErrorCode(upstreamCode, parsedMessage);
      message = parsedMessage ?? body;
    } catch {
      // body wasn't JSON - keep raw text as message, code stays "refresh_token_other"
    }
    throw createChatgptRefreshError(
      code,
      upstreamCode,
      `ChatGPT refresh failed: ${message}`,
    );
  }

  if (!response.ok) {
    await throwOAuthError("ChatGPT", "refresh", response);
  }

  const data = refreshResponseSchema.parse(await response.json());
  if (!data.access_token) {
    throw new Error("No access token in ChatGPT refresh response");
  }

  return {
    accessToken: data.access_token,
    refreshToken: data.refresh_token ?? null,
    expiresIn: data.expires_in,
    scopes: reportedOAuthScopes(data.scope, " "),
  };
}

export function getChatgptSecretName(): "CHATGPT_ACCESS_TOKEN" {
  return "CHATGPT_ACCESS_TOKEN";
}

export function getChatgptRefreshSecretName(): "CHATGPT_REFRESH_TOKEN" {
  return "CHATGPT_REFRESH_TOKEN";
}
