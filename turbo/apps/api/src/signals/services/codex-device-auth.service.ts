import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { coerce, literal, object, string } from "zod";

import type { DeviceAuthFailure } from "./model-provider-device-session.service";
import { subscriptionOAuthClientId } from "./subscription-oauth-client-id";
import { safeJsonParse, settle } from "../utils";

const CODEX_DEVICE_AUTH_ISSUER = "https://auth.openai.com";
const CODEX_DEVICE_AUTH_API_BASE_URL = `${CODEX_DEVICE_AUTH_ISSUER}/api/accounts`;
export const CODEX_DEVICE_AUTH_VERIFICATION_URL = `${CODEX_DEVICE_AUTH_ISSUER}/codex/device`;
const CODEX_DEVICE_AUTH_REDIRECT_URI = `${CODEX_DEVICE_AUTH_ISSUER}/deviceauth/callback`;
const CODEX_DEVICE_AUTH_POLL_INTERVAL_SECONDS = 5;

const codexDeviceUserCodeResponseSchema = object({
  device_auth_id: string().min(1),
  user_code: string().min(1).optional(),
  usercode: string().min(1).optional(),
  interval: coerce
    .number()
    .int()
    .positive()
    .default(CODEX_DEVICE_AUTH_POLL_INTERVAL_SECONDS),
});

const unsupportedRegionSchema = object({
  error: object({ code: literal("unsupported_country_region_territory") }),
});

const codexDeviceTokenResponseSchema = object({
  authorization_code: string().min(1),
  code_challenge: string().min(1),
  code_verifier: string().min(1),
});

const codexOAuthTokenResponseSchema = object({
  id_token: string().min(1),
  access_token: string().min(1),
  refresh_token: string().min(1),
});

type CodexDeviceUserCode = {
  readonly deviceAuthId: string;
  readonly userCode: string;
  readonly interval: number;
};

interface CodexAuthFailure extends DeviceAuthFailure {
  readonly status: "error";
}

type CodexDeviceTokenPollResult =
  | {
      readonly status: "pending";
    }
  | {
      readonly status: "complete";
      readonly authorizationCode: string;
      readonly codeVerifier: string;
    }
  | CodexAuthFailure;

type CodexOAuthTokens = {
  readonly idToken: string;
  readonly accessToken: string;
  readonly refreshToken: string;
};

async function readJsonResponse(response: Response): Promise<unknown> {
  const text = await response.text();
  const parsed = safeJsonParse(text);
  if (parsed === undefined) {
    throw new Error("OpenAI auth returned invalid JSON");
  }
  return parsed;
}

async function readAuthFailure(
  response: Response,
  fallback: string,
): Promise<CodexAuthFailure> {
  const text = (await response.text()).trim();
  if (unsupportedRegionSchema.safeParse(safeJsonParse(text)).success) {
    return {
      status: "error",
      code: "CODEX_UNSUPPORTED_REGION",
      message: "This subscription is unavailable in your current region.",
    };
  }
  return {
    status: "error",
    message: text
      ? `${fallback}: ${text.slice(0, 500)}`
      : `${fallback} with status ${response.status}`,
  };
}

async function fetchOpenAiAuthResponse(
  url: string,
  init: RequestInit,
  okStatuses: readonly [number, ...number[]],
): Promise<Response> {
  const acceptedResponse = await settle(accept(fetch(url, init), okStatuses));
  if (acceptedResponse.ok) {
    return acceptedResponse.value;
  }
  if (
    acceptedResponse.error instanceof HttpStatusError &&
    acceptedResponse.error.status >= 300
  ) {
    return acceptedResponse.error.response;
  }
  throw acceptedResponse.error;
}

export async function requestOpenAiDeviceUserCode(
  _signal: AbortSignal,
): Promise<CodexDeviceUserCode | CodexAuthFailure> {
  const response = await fetchOpenAiAuthResponse(
    `${CODEX_DEVICE_AUTH_API_BASE_URL}/deviceauth/usercode`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        client_id: subscriptionOAuthClientId("CODEX_OAUTH_CLIENT_ID"),
      }),
    },
    [200],
  );
  if (!response.ok) {
    return readAuthFailure(response, "Codex device code request failed");
  }

  const parsed = codexDeviceUserCodeResponseSchema.safeParse(
    await readJsonResponse(response),
  );
  if (!parsed.success) {
    throw new Error(
      "OpenAI auth returned an unrecognized device code response",
    );
  }
  const userCode = parsed.data.user_code ?? parsed.data.usercode;
  if (!userCode) {
    throw new Error("OpenAI auth returned a device code response without code");
  }
  return {
    deviceAuthId: parsed.data.device_auth_id,
    userCode,
    interval: parsed.data.interval,
  };
}

export async function pollOpenAiDeviceToken(
  args: {
    readonly deviceAuthId: string;
    readonly userCode: string;
  },
  _signal: AbortSignal,
): Promise<CodexDeviceTokenPollResult> {
  const response = await fetchOpenAiAuthResponse(
    `${CODEX_DEVICE_AUTH_API_BASE_URL}/deviceauth/token`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        device_auth_id: args.deviceAuthId,
        user_code: args.userCode,
      }),
    },
    [200, 403, 404],
  );

  if (!response.ok) {
    const failure = await readAuthFailure(response, "Codex device auth failed");
    // OpenAI also uses 403 and 404 while the user has not approved the code.
    if (!failure.code && (response.status === 403 || response.status === 404)) {
      return { status: "pending" };
    }
    return failure;
  }

  const parsed = codexDeviceTokenResponseSchema.safeParse(
    await readJsonResponse(response),
  );
  if (!parsed.success) {
    return {
      status: "error",
      message: "OpenAI auth returned an unrecognized device token response",
    };
  }
  return {
    status: "complete",
    authorizationCode: parsed.data.authorization_code,
    codeVerifier: parsed.data.code_verifier,
  };
}

export async function exchangeOpenAiAuthorizationCode(
  args: {
    readonly authorizationCode: string;
    readonly codeVerifier: string;
  },
  _signal: AbortSignal,
): Promise<CodexOAuthTokens | CodexAuthFailure> {
  const response = await fetchOpenAiAuthResponse(
    `${CODEX_DEVICE_AUTH_ISSUER}/oauth/token`,
    {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "authorization_code",
        code: args.authorizationCode,
        redirect_uri: CODEX_DEVICE_AUTH_REDIRECT_URI,
        client_id: subscriptionOAuthClientId("CODEX_OAUTH_CLIENT_ID"),
        code_verifier: args.codeVerifier,
      }),
    },
    [200],
  );

  if (!response.ok) {
    return readAuthFailure(response, "Codex token exchange failed");
  }

  const parsed = codexOAuthTokenResponseSchema.safeParse(
    await readJsonResponse(response),
  );
  if (!parsed.success) {
    throw new Error("OpenAI auth returned an unrecognized token response");
  }
  return {
    idToken: parsed.data.id_token,
    accessToken: parsed.data.access_token,
    refreshToken: parsed.data.refresh_token,
  };
}

export function authJsonFromTokens(tokens: CodexOAuthTokens): string {
  return JSON.stringify({
    OPENAI_API_KEY: null,
    tokens: {
      access_token: tokens.accessToken,
      refresh_token: tokens.refreshToken,
      account_id: "device-auth",
      id_token: tokens.idToken,
    },
  });
}
