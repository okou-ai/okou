import {
  isOAuthProviderHttpError,
  throwOAuthError,
} from "@okouai/connectors/auth-providers/oauth/error";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { command } from "ccstate";
import { delay } from "signal-timers";
import { number, object, string } from "zod";

import { ANTIGRAVITY_FIREWALL_SECRET } from "../../lib/model-provider-firewalls";
import { nowDate } from "../../lib/time";
import { rootSignal$ } from "../context/root";
import { db$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import { settle, settleIncludingAbort, throwIfAbort } from "../utils";
import {
  ANTIGRAVITY_TOKEN_URL,
  antigravityOAuthClient,
} from "./antigravity-oauth-client";
import { decryptStoredSecretValue } from "./crypto.utils";
import {
  SubscriptionCredentialDecryptionError,
  matchingPersonalSubscriptionAccountCiphertexts,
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
} from "./personal-subscription-refresh-persistence.service";

type AntigravityAccountUnavailableReason = "reconnect_required" | "missing";

export class AntigravityAccountUnavailable extends Error {
  readonly reason: AntigravityAccountUnavailableReason;
  readonly lastRefreshErrorCode?: string | null;

  constructor(
    reason: AntigravityAccountUnavailableReason,
    lastRefreshErrorCode?: string | null,
  ) {
    super("The Google AI account is unavailable. Connect it again.");
    this.reason = reason;
    this.lastRefreshErrorCode = lastRefreshErrorCode;
  }
}

export class AntigravityTokenRefreshError extends Error {
  constructor(message: string, options?: ErrorOptions) {
    super(message, options);
  }
}

export const ANTIGRAVITY_TOKEN_REFRESH_BUFFER_SECS = 60;

const REFRESH_TOKEN_SECRET = "ANTIGRAVITY_REFRESH_TOKEN";
const ACCESS_TOKEN_SECRET = ANTIGRAVITY_FIREWALL_SECRET;
const ACCESS_TOKEN_DESCRIPTION =
  "Personal antigravity account secret: ANTIGRAVITY_ACCESS_TOKEN";
const MAX_REFRESH_ATTEMPTS = 2;
const REFRESH_RETRY_BACKOFF_MS = 250;

const refreshResponseSchema = object({
  access_token: string().trim().min(1),
  expires_in: number().positive(),
});

function accessTokenNeedsRefresh(tokenExpiresAt: Date): boolean {
  const expiresAtSeconds = Math.floor(tokenExpiresAt.getTime() / 1000);
  const nowSeconds = Math.floor(nowDate().getTime() / 1000);
  return expiresAtSeconds <= nowSeconds + ANTIGRAVITY_TOKEN_REFRESH_BUFFER_SECS;
}

async function decryptAntigravitySecret(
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
    throw new SubscriptionCredentialDecryptionError(
      "antigravity",
      decrypted.error,
    );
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
    throw new AntigravityTokenRefreshError(
      "Google returned an invalid token refresh response",
      { cause: body.error },
    );
  }
  const parsed = refreshResponseSchema.safeParse(body.value);
  if (!parsed.success) {
    throw new AntigravityTokenRefreshError(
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
async function refreshAccessToken(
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
      AbortSignal.timeout(OAUTH_REFRESH_TIMEOUT_MS),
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
        throw new AntigravityTokenRefreshError(
          "Google AI access token refresh request failed",
          { cause: abortError },
        );
      }
      refreshSignal.throwIfAborted();
      attempt += 1;
      continue;
    }
    if (result.error instanceof AntigravityTokenRefreshError) {
      throw result.error;
    }
    throw new AntigravityTokenRefreshError(
      "Google AI access token refresh request failed",
      { cause: result.error },
    );
  }
}

interface AntigravityAccountScope {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
  readonly runId?: string;
}

interface AntigravitySecretRow {
  readonly name: string;
  readonly encryptedValue: string;
}

const readAntigravityAccountCiphertexts$ = command(
  async (
    { get },
    args: AntigravityAccountScope,
    signal: AbortSignal,
  ): Promise<PersonalSubscriptionAccountCiphertexts | null> => {
    const plan = personalSubscriptionAccountCiphertextsReadPlan({
      orgId: args.orgId,
      userId: args.userId,
      type: "antigravity",
      sourceId: args.accountId,
      ...(args.runId === undefined ? {} : { runId: args.runId }),
    });
    const rows = await get(db$)
      .select(plan.columns)
      .from(plan.from)
      .leftJoin(plan.join.table, plan.join.on)
      .where(plan.where);
    signal.throwIfAborted();
    return personalSubscriptionAccountCiphertextsFromRows(rows);
  },
);

function antigravityAccountScope(
  args: AntigravityAccountScope,
): AntigravityAccountScope {
  return {
    orgId: args.orgId,
    userId: args.userId,
    accountId: args.accountId,
    ...(args.runId === undefined ? {} : { runId: args.runId }),
  };
}

async function resolveCachedAntigravityAccessToken(
  args: {
    readonly ciphertexts: PersonalSubscriptionAccountCiphertexts;
    readonly forceRefresh?: boolean;
    readonly featureSwitchContext: FeatureSwitchContext;
  },
  signal: AbortSignal,
): Promise<{
  readonly accessToken: string;
  readonly expiry: Date;
  readonly refreshed: false;
} | null> {
  const tokenExpiresAt = args.ciphertexts.account.tokenExpiresAt;
  const accessSecret = args.ciphertexts.secrets.find((row) => {
    return row.name === ACCESS_TOKEN_SECRET;
  });
  if (
    args.forceRefresh === true ||
    !accessSecret ||
    tokenExpiresAt === null ||
    accessTokenNeedsRefresh(tokenExpiresAt)
  ) {
    return null;
  }
  const cachedAccessToken = await decryptAntigravitySecret(
    accessSecret.encryptedValue,
    args.featureSwitchContext,
    signal,
  );
  if (!cachedAccessToken.trim()) {
    throw new Error("Stored Google AI access token is empty");
  }
  return {
    accessToken: cachedAccessToken,
    expiry: tokenExpiresAt,
    refreshed: false,
  };
}

const handleRejectedAntigravityGrant$ = command(
  async (
    { set },
    args: AntigravityAccountScope & {
      readonly secret: AntigravitySecretRow;
      readonly errorCode: string;
    },
    signal: AbortSignal,
  ): Promise<AntigravityAccountUnavailable | AntigravityTokenRefreshError> => {
    const marked = await set(
      markPersonalSubscriptionGrantRejected$,
      {
        ...antigravityAccountScope(args),
        type: "antigravity",
        refreshSecretName: args.secret.name,
        expectedRefreshSecretEncryptedValue: args.secret.encryptedValue,
        accessTokenSecretName: ACCESS_TOKEN_SECRET,
        errorCode: args.errorCode,
      },
      signal,
    );
    if (!marked) {
      const current = await set(
        readAntigravityAccountCiphertexts$,
        antigravityAccountScope(args),
        signal,
      );
      if (!current) {
        return new AntigravityAccountUnavailable("missing");
      }
      if (current.account.needsReconnect) {
        return new AntigravityAccountUnavailable(
          "reconnect_required",
          current.account.lastRefreshErrorCode,
        );
      }
      return new AntigravityTokenRefreshError(
        "The Google AI account changed during token refresh",
      );
    }
    if (marked.disconnectedAt === null) {
      await publishPersonalModelProvidersChangedSafely(args.userId);
      signal.throwIfAborted();
    }
    return new AntigravityAccountUnavailable(
      "reconnect_required",
      args.errorCode,
    );
  },
);

const executeAntigravityRefreshAndPublish$ = command(
  async (
    { set },
    args: {
      readonly scope: AntigravityAccountScope;
      readonly refreshSecret: {
        readonly name: string;
        readonly encryptedValue: string;
      };
      readonly refreshToken: string;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly accessToken: string;
    readonly expiry: Date;
    readonly refreshed: boolean;
  }> => {
    const startedAt = nowDate().getTime();
    const refreshed = await refreshAccessToken(args.refreshToken, signal);
    signal.throwIfAborted();
    if (!refreshed.ok) {
      const rejectionError = await set(
        handleRejectedAntigravityGrant$,
        {
          ...args.scope,
          secret: args.refreshSecret,
          errorCode: refreshed.errorCode,
        },
        signal,
      );
      signal.throwIfAborted();
      throw rejectionError;
    }
    const expiry = new Date(startedAt + refreshed.data.expires_in * 1000);
    const persisted = await set(
      persistPersonalSubscriptionRefresh$,
      {
        ...args.scope,
        type: "antigravity",
        expectedRefreshSecret: args.refreshSecret,
        requireNotNeedsReconnect: true,
        tokenExpiresAt: expiry,
        secretWrites: [
          {
            name: ACCESS_TOKEN_SECRET,
            value: refreshed.data.access_token,
            description: ACCESS_TOKEN_DESCRIPTION,
          },
        ],
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!persisted) {
      const current = await set(
        readAntigravityAccountCiphertexts$,
        args.scope,
        signal,
      );
      if (!current) {
        throw new AntigravityAccountUnavailable("missing");
      }
      if (current.account.needsReconnect) {
        throw new AntigravityAccountUnavailable(
          "reconnect_required",
          current.account.lastRefreshErrorCode,
        );
      }
      const currentCached = await resolveCachedAntigravityAccessToken(
        {
          ciphertexts: current,
          forceRefresh: false,
          featureSwitchContext: args.featureSwitchContext,
        },
        signal,
      );
      if (currentCached) {
        return currentCached;
      }
      throw new AntigravityTokenRefreshError(
        "The Google AI account changed during token refresh",
      );
    }
    return {
      accessToken: refreshed.data.access_token,
      expiry,
      refreshed: true,
    };
  },
);

/**
 * Resolve a valid Google AI access token for the member's stored grant.
 * Reuses the KMS-encrypted access token persisted on the account until within
 * `ANTIGRAVITY_TOKEN_REFRESH_BUFFER_SECS` of expiry unless `forceRefresh` is set.
 */
export const refreshAntigravityAccessToken$ = command(
  async (
    { get, set },
    args: AntigravityAccountScope & {
      readonly forceRefresh?: boolean;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly prefetchedCiphertexts?: PersonalSubscriptionAccountCiphertexts | null;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly accessToken: string;
    readonly expiry: Date;
    readonly refreshed: boolean;
  }> => {
    const scope = antigravityAccountScope(args);
    const ciphertexts =
      args.prefetchedCiphertexts !== undefined && args.runId === undefined
        ? matchingPersonalSubscriptionAccountCiphertexts(
            args.prefetchedCiphertexts,
            {
              orgId: args.orgId,
              userId: args.userId,
              type: "antigravity",
              sourceId: args.accountId,
            },
          )
        : await set(readAntigravityAccountCiphertexts$, scope, signal);
    if (ciphertexts?.account.needsReconnect) {
      throw new AntigravityAccountUnavailable(
        "reconnect_required",
        ciphertexts.account.lastRefreshErrorCode,
      );
    }
    const refreshSecret = ciphertexts?.secrets.find((row) => {
      return row.name === REFRESH_TOKEN_SECRET;
    });
    if (!ciphertexts || !refreshSecret) {
      throw new AntigravityAccountUnavailable("missing");
    }
    const cached = await resolveCachedAntigravityAccessToken(
      {
        ciphertexts,
        ...(args.forceRefresh === undefined
          ? {}
          : { forceRefresh: args.forceRefresh }),
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    if (cached) {
      return cached;
    }
    const refreshToken = await decryptAntigravitySecret(
      refreshSecret.encryptedValue,
      args.featureSwitchContext,
      signal,
    );
    if (!refreshToken.trim()) {
      throw new AntigravityAccountUnavailable("missing");
    }
    // Upstream token refresh and DB publication follow the API root lifecycle
    // so publication completes before callers observe cancellation.
    const published = await set(
      executeAntigravityRefreshAndPublish$,
      {
        scope,
        refreshSecret,
        refreshToken,
        featureSwitchContext: args.featureSwitchContext,
      },
      get(rootSignal$),
    );
    signal.throwIfAborted();
    return {
      accessToken: published.accessToken,
      expiry: published.expiry,
      refreshed: published.refreshed,
    };
  },
);
