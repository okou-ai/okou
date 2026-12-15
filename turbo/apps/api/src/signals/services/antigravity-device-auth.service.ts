import { createHash } from "node:crypto";

import { HttpStatusError } from "@okouai/connectors/accept";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command } from "ccstate";
import { number, object, string } from "zod";

import { logger } from "../../lib/log";
import { ANTIGRAVITY_FIREWALL_SECRET } from "../../lib/model-provider-firewalls";
import { now, nowDate } from "../../lib/time";
import { settle, settleIncludingAbort } from "../utils";
import type { DeviceAccount } from "./model-provider-device-session.service";
import { readAntigravityEphemeralUsage$ } from "./antigravity-ephemeral-usage.service";
import {
  ANTIGRAVITY_TOKEN_URL,
  antigravityOAuthClient,
} from "./antigravity-oauth-client";
import {
  AntigravityCloudCodeForbiddenError,
  fetchAntigravitySubscriptionMetadata,
} from "./antigravity-usage.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import type { PersonalProviderAccountMetadata } from "./model-provider-account-identity";
import { upsertPersonalModelProviderAccount$ } from "./model-provider-account.service";
import { buildUsageCacheSnapshot } from "./model-provider-subscription-usage.service";
import { usageAuthRetryAfterMs } from "./subscription-usage-cache";

const L = logger("antigravity-device-auth.service");

// Google OAuth for the official Antigravity desktop client, as used by
// NoeFabris/opencode-antigravity-auth. Internal staff pilot only.
const AUTHORIZE_URL = "https://accounts.google.com/o/oauth2/v2/auth";
const USERINFO_URL = "https://www.googleapis.com/oauth2/v1/userinfo?alt=json";
// The client's registered loopback redirect. Nothing listens there: the
// member copies the address Google redirects to and pastes it back.
const REDIRECT_URI = "http://localhost:51121/oauth-callback";
// agy signs out a personal sign-in whose token lacks the AI Code scope, so
// the grant must carry it like the CLI's own consumer sign-in does.
const AICODE_SCOPE = "https://www.googleapis.com/auth/aicode";
const SCOPES = [
  "https://www.googleapis.com/auth/cloud-platform",
  "https://www.googleapis.com/auth/userinfo.email",
  "https://www.googleapis.com/auth/userinfo.profile",
  "https://www.googleapis.com/auth/cclog",
  "https://www.googleapis.com/auth/experimentsandconfigs",
  AICODE_SCOPE,
].join(" ");
const INITIAL_SUBSCRIPTION_METADATA_TIMEOUT_MS = 2000;
const tokenResponseSchema = object({
  access_token: string().trim().min(1),
  refresh_token: string().min(1).optional(),
  expires_in: number().optional(),
  scope: string(),
});

const userInfoSchema = object({
  id: string().min(1),
  email: string().min(1),
});

type Owner = { readonly orgId: string; readonly userId: string };

function codeChallenge(verifier: string): string {
  return createHash("sha256").update(verifier).digest("base64url");
}

export function googleErrorMessage(error: unknown, fallback: string): string {
  return error instanceof Error ? error.message.slice(0, 500) : fallback;
}

export function antigravityApprovalUrl(args: {
  readonly clientId: string;
  readonly state: string;
  readonly codeVerifier: string;
}): string {
  const url = new URL(AUTHORIZE_URL);
  url.searchParams.set("client_id", args.clientId);
  url.searchParams.set("response_type", "code");
  url.searchParams.set("redirect_uri", REDIRECT_URI);
  url.searchParams.set("scope", SCOPES);
  url.searchParams.set("code_challenge", codeChallenge(args.codeVerifier));
  url.searchParams.set("code_challenge_method", "S256");
  url.searchParams.set("state", args.state);
  url.searchParams.set("access_type", "offline");
  url.searchParams.set("prompt", "consent");
  return url.toString();
}

/**
 * Accept the full redirect address Google navigated to, or its bare `code`.
 * A pasted address must carry this session's `state`.
 */
export function parseGoogleInput(raw: string, expectedState: string): string {
  const input = raw.trim();
  const url = URL.canParse(input) ? new URL(input) : null;
  if (!url) {
    if (/^[\w./~%-]+$/u.test(input)) {
      return decodeURIComponent(input);
    }
    throw new Error("Paste the full address from your browser to continue");
  }
  const denied = url.searchParams.get("error");
  if (denied) {
    throw new Error(`Google sign-in was not approved: ${denied}`);
  }
  const code = url.searchParams.get("code");
  if (!code) {
    throw new Error("The pasted address has no authorization code");
  }
  if (url.searchParams.get("state") !== expectedState) {
    throw new Error("The pasted address belongs to another sign-in");
  }
  return code;
}

async function exchangeAuthorizationCode(
  args: {
    readonly clientId: string;
    readonly clientSecret: string;
    readonly code: string;
    readonly codeVerifier: string;
  },
  signal: AbortSignal,
) {
  const response = await fetch(ANTIGRAVITY_TOKEN_URL, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      client_id: args.clientId,
      client_secret: args.clientSecret,
      code: args.code,
      grant_type: "authorization_code",
      redirect_uri: REDIRECT_URI,
      code_verifier: args.codeVerifier,
    }),
    signal,
  });
  if (!response.ok) {
    const detail = (await response.text()).trim().slice(0, 300);
    throw new Error(
      `Google token exchange failed with status ${response.status}${
        detail ? `: ${detail}` : ""
      }`,
    );
  }
  const tokens = tokenResponseSchema.safeParse(await response.json());
  if (!tokens.success) {
    throw new Error("Google returned an unrecognized token response");
  }
  if (!tokens.data.refresh_token) {
    throw new Error("Google did not grant offline access. Sign in again.");
  }
  if (!tokens.data.scope.split(" ").includes(AICODE_SCOPE)) {
    throw new Error(
      "Google did not grant Antigravity access. Sign in again and allow every requested permission.",
    );
  }
  return {
    accessToken: tokens.data.access_token,
    refreshToken: tokens.data.refresh_token,
    expiresIn: tokens.data.expires_in,
  };
}

async function fetchGoogleIdentity(accessToken: string, signal: AbortSignal) {
  const response = await fetch(USERINFO_URL, {
    headers: { Authorization: `Bearer ${accessToken}` },
    signal,
  });
  if (!response.ok) {
    throw new Error(
      `Google account lookup failed with status ${response.status}`,
    );
  }
  const identity = userInfoSchema.safeParse(await response.json());
  if (!identity.success) {
    throw new Error("Google returned an unrecognized account profile");
  }
  return identity.data;
}

const readInitialSubscriptionMetadata$ = command(
  async (
    { set },
    args: Owner & {
      readonly accessToken: string;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<PersonalProviderAccountMetadata> => {
    // The one-time Google code has already been exchanged. Both optional Cloud
    // Code reads share a deadline so a stalled response cannot hold the grant.
    const lookupSignal = AbortSignal.any([
      signal,
      AbortSignal.timeout(INITIAL_SUBSCRIPTION_METADATA_TIMEOUT_MS),
    ]);
    const useEphemeral = isFeatureEnabled(
      FeatureSwitchKey.AntigravitySandboxSubscriptionUsage,
      args.featureSwitchContext,
    );
    const result = await settleIncludingAbort(
      useEphemeral
        ? set(
            readAntigravityEphemeralUsage$,
            {
              accessToken: args.accessToken,
              overallDeadlineMs: INITIAL_SUBSCRIPTION_METADATA_TIMEOUT_MS,
            },
            lookupSignal,
          )
        : fetchAntigravitySubscriptionMetadata(
            {
              accessToken: args.accessToken,
            },
            lookupSignal,
          ),
    );
    signal.throwIfAborted();
    if (!result.ok) {
      const error = result.error;
      L.warn("failed to read initial antigravity subscription metadata", {
        errorName: error instanceof Error ? error.name : "unknown",
        ...(error instanceof AntigravityCloudCodeForbiddenError
          ? error.logFields
          : error instanceof HttpStatusError
            ? { upstreamStatus: error.status }
            : {}),
        orgId: args.orgId,
        userId: args.userId,
      });
      return error instanceof AntigravityCloudCodeForbiddenError
        ? {
            subscriptionUsageCache: {
              usageRetryAfterMs: usageAuthRetryAfterMs(now()),
            },
          }
        : {};
    }
    const metadata = result.value;
    if (!metadata) {
      return {};
    }
    const { subscriptionUsage, ...plan } = metadata;
    return {
      ...plan,
      ...(subscriptionUsage
        ? { subscriptionUsageCache: buildUsageCacheSnapshot(metadata) }
        : {}),
    };
  },
);

export const importAntigravityAccount$ = command(
  async (
    { get, set },
    account: DeviceAccount,
    code: string,
    codeVerifier: string,
    signal: AbortSignal,
  ) => {
    const client = antigravityOAuthClient();
    if (!client) {
      return { message: "Google AI sign-in is not configured" };
    }
    const exchangeStartedAt = nowDate().getTime();
    const tokens = await settle(
      exchangeAuthorizationCode(
        {
          ...client,
          code,
          codeVerifier,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!tokens.ok) {
      return {
        message: googleErrorMessage(tokens.error, "Google AI sign-in failed"),
      };
    }
    const identity = await settle(
      fetchGoogleIdentity(tokens.value.accessToken, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!identity.ok) {
      return {
        message: googleErrorMessage(identity.error, "Google AI sign-in failed"),
      };
    }
    const featureSwitchContext = await get(
      userFeatureSwitchContext(account.orgId, account.userId),
    );
    signal.throwIfAborted();
    const subscriptionMetadata = await set(
      readInitialSubscriptionMetadata$,
      {
        orgId: account.orgId,
        userId: account.userId,
        accessToken: tokens.value.accessToken,
        featureSwitchContext,
      },
      signal,
    );
    const initialTokenExpiresAt =
      typeof tokens.value.expiresIn === "number" &&
      Number.isFinite(tokens.value.expiresIn) &&
      tokens.value.expiresIn > 0
        ? new Date(exchangeStartedAt + tokens.value.expiresIn * 1000)
        : null;

    const imported = await settle(
      set(
        upsertPersonalModelProviderAccount$,
        {
          ...account,
          authMethod: null,
          secretValues: {
            ANTIGRAVITY_REFRESH_TOKEN: tokens.value.refreshToken,
            ...(initialTokenExpiresAt
              ? { [ANTIGRAVITY_FIREWALL_SECRET]: tokens.value.accessToken }
              : {}),
          },
          metadata: {
            externalAccountId: identity.value.id,
            accountEmail: identity.value.email,
            ...(initialTokenExpiresAt
              ? { tokenExpiresAt: initialTokenExpiresAt }
              : {}),
            ...subscriptionMetadata,
          },
          featureSwitchContext,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    return imported.ok
      ? imported.value
      : {
          message: googleErrorMessage(
            imported.error,
            "Google AI sign-in failed",
          ),
        };
  },
);
