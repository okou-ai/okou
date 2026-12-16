import { createHash } from "node:crypto";

import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { throwOAuthError } from "@okouai/connectors/auth-providers/oauth/error";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command } from "ccstate";
import { object, string } from "zod";

import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import { subscriptionOAuthClientId } from "./subscription-oauth-client-id";
import {
  safeJsonParse,
  safeSync,
  settle,
  settleIncludingAbort,
  tapError,
} from "../utils";
import { readClaudeCodeEphemeralUsage$ } from "./claude-code-ephemeral-usage.service";
import {
  fetchClaudeCodeProfileMetadata,
  fetchClaudeCodeSubscriptionMetadata,
  isClaudeCodeUsageRequestError,
} from "./claude-code-usage.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import type { PersonalProviderAccountMetadata } from "./model-provider-account-identity";
import { upsertPersonalModelProviderAccount$ } from "./model-provider-account.service";
import type { DeviceAccount } from "./model-provider-device-session.service";
import { buildUsageCacheSnapshot } from "./model-provider-subscription-usage.service";
import { usageAuthRetryAfterMs } from "./subscription-usage-cache";

const L = logger("claude-code-device-auth.service");
const INITIAL_SUBSCRIPTION_METADATA_TIMEOUT_MS = 2000;

const CLAUDE_CODE_DEVICE_AUTH_AUTHORIZE_URL =
  "https://claude.com/cai/oauth/authorize";
const CLAUDE_CODE_DEVICE_AUTH_TOKEN_URL =
  "https://platform.claude.com/v1/oauth/token";
const CLAUDE_CODE_DEVICE_AUTH_REDIRECT_URI =
  "https://platform.claude.com/oauth/code/callback";
const CLAUDE_CODE_DEVICE_AUTH_SCOPE = "user:profile user:inference";
const CLAUDE_CODE_DEVICE_AUTH_TOKEN_TTL_SECONDS = 365 * 24 * 60 * 60;

const claudeCodeOAuthTokenResponseSchema = object({
  access_token: string().min(1),
});

type ClaudeCodeOAuthTokens = {
  readonly accessToken: string;
};

export function claudeCodeApprovalUrl(args: {
  readonly state: string;
  readonly codeVerifier: string;
}): string {
  const url = new URL(CLAUDE_CODE_DEVICE_AUTH_AUTHORIZE_URL);
  url.searchParams.set("code", "true");
  url.searchParams.set(
    "client_id",
    subscriptionOAuthClientId("CLAUDE_CODE_OAUTH_CLIENT_ID"),
  );
  url.searchParams.set("response_type", "code");
  url.searchParams.set("redirect_uri", CLAUDE_CODE_DEVICE_AUTH_REDIRECT_URI);
  url.searchParams.set("scope", CLAUDE_CODE_DEVICE_AUTH_SCOPE);
  url.searchParams.set(
    "code_challenge",
    createHash("sha256").update(args.codeVerifier).digest("base64url"),
  );
  url.searchParams.set("code_challenge_method", "S256");
  url.searchParams.set("state", args.state);
  return url.toString();
}

async function readJsonResponse(response: Response): Promise<unknown> {
  const text = await response.text();
  const parsed = safeJsonParse(text);
  if (parsed === undefined) {
    throw new Error("Claude Code OAuth returned invalid JSON");
  }
  return parsed;
}

export function parseClaudeCodeInput(args: {
  readonly raw: string;
  readonly expectedState: string;
}): string {
  const trimmed = args.raw.trim();
  if (!trimmed) {
    throw new Error("Paste the Claude Code authorization code to continue");
  }

  const fromUrl = safeSync(() => {
    const url = new URL(trimmed);
    return {
      code: url.searchParams.get("code"),
      state: url.searchParams.get("state"),
    };
  });
  if (!("error" in fromUrl) && fromUrl.ok.code) {
    assertStateMatches(fromUrl.ok.state, args.expectedState);
    return fromUrl.ok.code;
  }

  const [code, state] = trimmed.split("#", 2);
  if (!code) {
    throw new Error("Claude Code authorization code is missing");
  }
  assertStateMatches(state ?? null, args.expectedState);
  return code;
}

function assertStateMatches(
  providedState: string | null,
  expectedState: string,
): void {
  if (providedState && providedState !== expectedState) {
    throw new Error(
      "Claude Code authorization code belongs to another session",
    );
  }
}

export async function exchangeClaudeCodeAuthorizationCode(
  args: {
    readonly authorizationCode: string;
    readonly state: string;
    readonly codeVerifier: string;
  },
  _signal: AbortSignal,
): Promise<ClaudeCodeOAuthTokens> {
  const acceptedResponse = await settle(
    accept(
      fetch(CLAUDE_CODE_DEVICE_AUTH_TOKEN_URL, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          grant_type: "authorization_code",
          code: args.authorizationCode,
          redirect_uri: CLAUDE_CODE_DEVICE_AUTH_REDIRECT_URI,
          client_id: subscriptionOAuthClientId("CLAUDE_CODE_OAUTH_CLIENT_ID"),
          code_verifier: args.codeVerifier,
          state: args.state,
          expires_in: CLAUDE_CODE_DEVICE_AUTH_TOKEN_TTL_SECONDS,
        }),
      }),
      [200],
    ),
  );
  let response: Response;
  if (acceptedResponse.ok) {
    response = acceptedResponse.value;
  } else if (
    acceptedResponse.error instanceof HttpStatusError &&
    acceptedResponse.error.status >= 300
  ) {
    response = acceptedResponse.error.response;
  } else {
    throw acceptedResponse.error;
  }

  if (!response.ok) {
    await throwOAuthError("Claude Code", "exchange", response);
  }

  const parsed = claudeCodeOAuthTokenResponseSchema.safeParse(
    await readJsonResponse(response),
  );
  if (!parsed.success) {
    throw new Error(
      "Claude Code OAuth returned an unrecognized token response",
    );
  }
  return { accessToken: parsed.data.access_token };
}

const readInitialClaudeCodeMetadata$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly accessToken: string;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<PersonalProviderAccountMetadata | undefined> => {
    if (
      !isFeatureEnabled(
        FeatureSwitchKey.SandboxSubscriptionUsage,
        args.featureSwitchContext,
      )
    ) {
      return await tapError(
        fetchClaudeCodeSubscriptionMetadata(
          { accessToken: args.accessToken },
          signal,
        ),
      );
    }

    // Profile lookup verifies account identity and planType (pro/max/ultra)
    // directly while the ephemeral sandbox usage probe stays bounded so a slow
    // or unavailable runner cannot block OAuth binding.
    const usageSignal = AbortSignal.any([
      signal,
      AbortSignal.timeout(INITIAL_SUBSCRIPTION_METADATA_TIMEOUT_MS),
    ]);
    const [profileResult, usageResult] = await Promise.all([
      settleIncludingAbort(
        fetchClaudeCodeProfileMetadata(
          { accessToken: args.accessToken },
          signal,
        ),
      ),
      settleIncludingAbort(
        set(
          readClaudeCodeEphemeralUsage$,
          {
            accessToken: args.accessToken,
            overallDeadlineMs: INITIAL_SUBSCRIPTION_METADATA_TIMEOUT_MS,
          },
          usageSignal,
        ),
      ),
    ]);
    signal.throwIfAborted();

    if (!profileResult.ok) {
      const error = profileResult.error;
      L.warn("failed to read initial claude code profile metadata", {
        errorName: error instanceof Error ? error.name : "unknown",
        ...(error instanceof HttpStatusError
          ? { upstreamStatus: error.status }
          : {}),
        orgId: args.orgId,
        userId: args.userId,
      });
    }
    const profile = profileResult.ok ? profileResult.value : undefined;

    if (!usageResult.ok) {
      const error = usageResult.error;
      L.warn("failed to read initial claude code subscription usage", {
        errorName: error instanceof Error ? error.name : "unknown",
        ...(isClaudeCodeUsageRequestError(error)
          ? { upstreamStatus: error.status }
          : {}),
        orgId: args.orgId,
        userId: args.userId,
      });
      if (
        isClaudeCodeUsageRequestError(error) &&
        (error.status === 401 || error.status === 403)
      ) {
        return {
          ...profile,
          subscriptionUsageCache: {
            usageRetryAfterMs: usageAuthRetryAfterMs(now()),
          },
        };
      }
      return profile;
    }

    const usage = usageResult.value;
    return {
      ...profile,
      subscriptionResetPeriod: usage.subscriptionResetPeriod,
      subscriptionNextResetAt: usage.subscriptionNextResetAt,
      subscriptionUsageCache: buildUsageCacheSnapshot({
        ...profile,
        ...usage,
      }),
    };
  },
);

export const importClaudeCodeOAuthToken$ = command(
  async (
    { get, set },
    account: DeviceAccount,
    accessToken: string,
    signal: AbortSignal,
  ) => {
    const featureSwitchContext = await get(
      userFeatureSwitchContext(account.orgId, account.userId),
    );
    signal.throwIfAborted();
    const metadata = await set(
      readInitialClaudeCodeMetadata$,
      {
        orgId: account.orgId,
        userId: account.userId,
        accessToken,
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    return await set(
      upsertPersonalModelProviderAccount$,
      {
        ...account,
        authMethod: null,
        secretValues: { CLAUDE_CODE_OAUTH_TOKEN: accessToken },
        metadata,
        featureSwitchContext,
      },
      signal,
    );
  },
);
