import { refreshGrokToken } from "@okouai/connectors/auth-providers/model-providers/grok-oauth/oauth";
import {
  isOAuthProviderHttpError,
  throwOAuthError,
} from "@okouai/connectors/auth-providers/oauth/error";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { command } from "ccstate";
import { delay } from "signal-timers";
import { number, object, string } from "zod";

import { ANTIGRAVITY_FIREWALL_SECRET } from "../../lib/model-provider-firewalls";
import { deadlineAfter, nowDate } from "../../lib/time";
import { rootSignal$ } from "../context/root";
import { db$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely$ } from "../external/realtime";
import { settle, settleIncludingAbort, throwIfAbort } from "../utils";
import {
  ANTIGRAVITY_TOKEN_URL,
  antigravityOAuthClient,
} from "./antigravity-oauth-client";
import { decryptStoredSecretValue } from "./crypto.utils";
import {
  SubscriptionCredentialDecryptionError,
  personalSubscriptionAccountCiphertextsFromRows,
  personalSubscriptionAccountCiphertextsReadPlan,
  type PersonalSubscriptionAccountCiphertexts,
} from "./model-provider-account.service";
import {
  isFetchNetworkError,
  isRetryableOAuthRefreshResponse,
  OAUTH_REFRESH_TIMEOUT_MS,
} from "./oauth-refresh-failure.service";
import {
  markPersonalSubscriptionGrantRejected$,
  persistPersonalSubscriptionRefresh$,
  runSubscriptionQuery$,
  type ExpectedRefreshSecret,
} from "./personal-subscription-refresh-persistence.service";
import { subscriptionOAuthClientId } from "./subscription-oauth-client-id";

export const RUN_ACCESS_SECRETS = {
  antigravity: ANTIGRAVITY_FIREWALL_SECRET,
  grok: "GROK_ACCESS_TOKEN",
} as const;

type Provider = keyof typeof RUN_ACCESS_SECRETS;
const refreshSecrets = {
  antigravity: "ANTIGRAVITY_REFRESH_TOKEN",
  grok: "GROK_REFRESH_TOKEN",
} as const;

export class RunAccountUnavailable extends Error {
  constructor(readonly reason: "reconnect_required" | "missing") {
    super("The subscription account is unavailable.");
  }
}

export class RunTokenRefreshError extends Error {}

export const RUN_TOKEN_REFRESH_BUFFER_SECS = 60;

const MAX_REFRESH_ATTEMPTS = 2;
const REFRESH_RETRY_BACKOFF_MS = 250;

const refreshResponseSchema = object({
  access_token: string().trim().min(1),
  expires_in: number().positive(),
});

function accessTokenNeedsRefresh(tokenExpiresAt: Date): boolean {
  const expiresAtSeconds = Math.floor(tokenExpiresAt.getTime() / 1000);
  const nowSeconds = Math.floor(nowDate().getTime() / 1000);
  return expiresAtSeconds <= nowSeconds + RUN_TOKEN_REFRESH_BUFFER_SECS;
}

async function decryptSecret(
  provider: Provider,
  encryptedValue: string,
  featureSwitchContext: FeatureSwitchContext,
  signal: AbortSignal,
): Promise<string> {
  const decrypted = await settle(
    decryptStoredSecretValue(encryptedValue, featureSwitchContext),
    signal,
  );
  signal.throwIfAborted();
  if (!decrypted.ok) {
    throw new SubscriptionCredentialDecryptionError(provider, decrypted.error);
  }
  return decrypted.value;
}

async function attemptRefreshAccessToken(
  client: { readonly clientId: string; readonly clientSecret: string },
  refreshToken: string,
  attemptSignal: AbortSignal,
) {
  const response = await fetch(ANTIGRAVITY_TOKEN_URL, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      client_id: client.clientId,
      client_secret: client.clientSecret,
      grant_type: "refresh_token",
      refresh_token: refreshToken,
    }),
    signal: attemptSignal,
  });
  if (!response.ok) {
    await throwOAuthError("antigravity", "refresh", response);
  }
  const body = await settle(response.json(), attemptSignal);
  attemptSignal.throwIfAborted();
  if (!body.ok) {
    throw new RunTokenRefreshError(
      "Google returned an invalid token refresh response",
      { cause: body.error },
    );
  }
  const parsed = refreshResponseSchema.safeParse(body.value);
  if (!parsed.success) {
    throw new RunTokenRefreshError(
      "Google returned an unrecognized token refresh response",
    );
  }
  return parsed.data;
}

/**
 * Exchange the stored refresh token for a fresh access token. Google keeps the
 * refresh token valid across refreshes, so the stored value is not rotated and
 * transient 5xx / network failures can safely retry once under a bounded
 * per-attempt timeout.
 */
async function refreshAntigravityToken(
  refreshToken: string,
  refreshSignal: AbortSignal,
) {
  const client = antigravityOAuthClient();
  if (!client) {
    throw new Error("Google AI sign-in is not configured");
  }
  let attempt = 1;
  while (true) {
    const attemptSignal = AbortSignal.any([
      refreshSignal,
      deadlineAfter(OAUTH_REFRESH_TIMEOUT_MS),
    ]);
    const result = await settle(
      attemptRefreshAccessToken(client, refreshToken, attemptSignal),
      refreshSignal,
    );
    refreshSignal.throwIfAborted();
    if (result.ok) {
      return { ok: true, data: result.value } as const;
    }
    if (
      isOAuthProviderHttpError(result.error) &&
      result.error.oauthError === "invalid_grant"
    ) {
      return { ok: false, errorCode: result.error.oauthError } as const;
    }
    if (
      attempt < MAX_REFRESH_ATTEMPTS &&
      !refreshSignal.aborted &&
      (isRetryableOAuthRefreshResponse(result.error) ||
        isFetchNetworkError(result.error))
    ) {
      const retryDelay = await settleIncludingAbort(
        delay(REFRESH_RETRY_BACKOFF_MS * attempt, {
          signal: refreshSignal,
        }),
      );
      if (!retryDelay.ok) {
        const abortError = refreshSignal.aborted
          ? refreshSignal.reason
          : retryDelay.error;
        throwIfAbort(abortError);
        throw new RunTokenRefreshError(
          "Google AI access token refresh request failed",
          { cause: abortError },
        );
      }
      refreshSignal.throwIfAborted();
      attempt += 1;
      continue;
    }
    if (result.error instanceof RunTokenRefreshError) {
      throw result.error;
    }
    throw new RunTokenRefreshError(
      "Google AI access token refresh request failed",
      { cause: result.error },
    );
  }
}

interface RunAccountScope {
  readonly type: Provider;
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
  readonly runId: string;
}

const readRunAccount$ = command(
  async ({ get }, scope: RunAccountScope, signal: AbortSignal) => {
    const plan = personalSubscriptionAccountCiphertextsReadPlan({
      ...scope,
      sourceId: scope.accountId,
    });
    const read = get(db$)
      .select(plan.columns)
      .from(plan.from)
      .leftJoin(plan.join.table, plan.join.on)
      .where(plan.where);
    const rows = await get(runSubscriptionQuery$)(read, signal);
    signal.throwIfAborted();
    const bundle = personalSubscriptionAccountCiphertextsFromRows(rows);
    if (
      !bundle ||
      (scope.type === "grok" && !bundle.account.externalAccountId)
    ) {
      throw new RunAccountUnavailable("missing");
    }
    if (bundle.account.needsReconnect) {
      throw new RunAccountUnavailable("reconnect_required");
    }
    return bundle;
  },
);

interface AccessGrant {
  readonly accessToken: string;
  readonly expiry: Date;
  readonly refreshed: boolean;
}

async function cachedAccessToken(
  type: Provider,
  bundle: PersonalSubscriptionAccountCiphertexts,
  featureSwitchContext: FeatureSwitchContext,
  signal: AbortSignal,
): Promise<AccessGrant | null> {
  const { tokenExpiresAt } = bundle.account;
  const accessSecret = bundle.secrets.find((row) => {
    return row.name === RUN_ACCESS_SECRETS[type];
  });
  if (
    !accessSecret ||
    !tokenExpiresAt ||
    accessTokenNeedsRefresh(tokenExpiresAt)
  ) {
    return null;
  }
  const accessToken = await decryptSecret(
    type,
    accessSecret.encryptedValue,
    featureSwitchContext,
    signal,
  );
  if (!accessToken.trim()) {
    throw new Error("Stored subscription access token is empty");
  }
  return { accessToken, expiry: tokenExpiresAt, refreshed: false };
}

async function exchangeRefreshToken(
  type: Provider,
  refreshToken: string,
  subject: string | null,
  signal: AbortSignal,
) {
  if (type === "antigravity") {
    return refreshAntigravityToken(refreshToken, signal);
  }
  if (!subject) {
    throw new RunAccountUnavailable("missing");
  }
  const clientId = subscriptionOAuthClientId("GROK_OAUTH_CLIENT_ID");
  // A rotating grant may be consumed even if the response is lost.
  const result = await settle(
    refreshGrokToken(
      clientId,
      refreshToken,
      subject,
      AbortSignal.any([signal, deadlineAfter(OAUTH_REFRESH_TIMEOUT_MS)]),
    ),
    signal,
  );
  if (!result.ok) {
    throw new RunTokenRefreshError("Grok access token refresh failed");
  }
  return result.value;
}

function secretWrite(type: Provider, name: string, value: string) {
  return {
    name,
    value,
    description: `Personal ${type} account secret: ${name}`,
  };
}

const refreshAndPublish$ = command(
  async (
    { set },
    args: {
      readonly scope: RunAccountScope;
      readonly refreshSecret: ExpectedRefreshSecret;
      readonly refreshToken: string;
      readonly subject: string | null;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<AccessGrant> => {
    const { scope, refreshSecret, featureSwitchContext } = args;
    const { type } = scope;
    const accessName = RUN_ACCESS_SECRETS[type];
    const startedAt = nowDate().getTime();
    const refreshed = await exchangeRefreshToken(
      type,
      args.refreshToken,
      args.subject,
      signal,
    );
    signal.throwIfAborted();
    if (refreshed.ok) {
      const { data } = refreshed;
      const expiry = new Date(startedAt + data.expires_in * 1000);
      const secretWrites = [secretWrite(type, accessName, data.access_token)];
      if ("refresh_token" in data) {
        // Re-encrypt even an unchanged Grok token so a late rejection of
        // this exchange cannot invalidate the newly verified grant.
        secretWrites.push(
          secretWrite(type, refreshSecret.name, data.refresh_token),
        );
      }
      const persisted = await set(
        persistPersonalSubscriptionRefresh$,
        {
          ...scope,
          expectedRefreshSecret: refreshSecret,
          // A competing exchange can see invalid_grant before the only
          // successful rotation publishes. Only that same grant can heal it.
          requireNotNeedsReconnect: type === "antigravity",
          clearReconnectState: type === "grok",
          tokenExpiresAt: expiry,
          secretWrites,
          featureSwitchContext,
        },
        signal,
      );
      if (persisted) {
        // Keep any rotation, but never hand the host a grant already due for refresh.
        if (accessTokenNeedsRefresh(expiry)) {
          throw new RunTokenRefreshError(
            "The refreshed access token has no usable lifetime",
          );
        }
        return { accessToken: data.access_token, expiry, refreshed: true };
      }
    } else {
      const marked = await set(
        markPersonalSubscriptionGrantRejected$,
        {
          ...scope,
          refreshSecretName: refreshSecret.name,
          expectedRefreshSecretEncryptedValue: refreshSecret.encryptedValue,
          accessTokenSecretName: accessName,
          errorCode: refreshed.errorCode,
        },
        signal,
      );
      if (marked) {
        if (marked.disconnectedAt === null) {
          await set(publishPersonalModelProvidersChangedSafely$, scope);
          signal.throwIfAborted();
        }
        throw new RunAccountUnavailable("reconnect_required");
      }
    }

    // Reconnect, disconnect or another refresh won. Never return the losing token.
    const current = await set(readRunAccount$, scope, signal);
    const cached = await cachedAccessToken(
      type,
      current,
      featureSwitchContext,
      signal,
    );
    if (!cached) {
      throw new RunTokenRefreshError(
        "The account changed during token refresh",
      );
    }
    return cached;
  },
);

/** Resolve only the account pinned to this Run, independent of later switches. */
export const resolveRunAccessToken$ = command(
  async (
    { get, set },
    args: RunAccountScope & {
      readonly forceRefresh: boolean;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<AccessGrant> => {
    const { featureSwitchContext, forceRefresh, ...scope } = args;
    const bundle = await set(readRunAccount$, scope, signal);
    const refreshSecret = bundle.secrets.find((row) => {
      return row.name === refreshSecrets[scope.type];
    });
    if (!refreshSecret) {
      throw new RunAccountUnavailable("missing");
    }
    if (!forceRefresh) {
      const cached = await cachedAccessToken(
        scope.type,
        bundle,
        featureSwitchContext,
        signal,
      );
      if (cached) {
        return cached;
      }
    }
    const refreshToken = await decryptSecret(
      scope.type,
      refreshSecret.encryptedValue,
      featureSwitchContext,
      signal,
    );
    if (!refreshToken.trim()) {
      throw new RunAccountUnavailable("missing");
    }
    // Upstream token refresh and DB publication follow the API root lifecycle
    // so publication completes before callers observe cancellation.
    const published = await set(
      refreshAndPublish$,
      {
        scope,
        refreshSecret,
        refreshToken,
        subject: bundle.account.externalAccountId,
        featureSwitchContext,
      },
      get(rootSignal$),
    );
    signal.throwIfAborted();
    return published;
  },
);
