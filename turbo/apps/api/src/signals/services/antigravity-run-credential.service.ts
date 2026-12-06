import { command } from "ccstate";
import { and, count, eq, inArray, sql } from "drizzle-orm";
import { literal, number, object, string } from "zod";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
} from "@okouai/db/schema/model-provider-account";

import { ANTIGRAVITY_FIREWALL_SECRET } from "../../lib/model-provider-firewalls";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import { settle } from "../utils";
import {
  ANTIGRAVITY_TOKEN_URL,
  antigravityOAuthClient,
} from "./antigravity-oauth-client";
import { encryptStoredSecretValue } from "./crypto.utils";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import {
  SubscriptionCredentialDecryptionError,
  matchingPersonalSubscriptionAccountCiphertexts,
  personalSubscriptionAccountAccessCondition,
  personalSubscriptionAccountCiphertextsFromRows,
  personalSubscriptionAccountCiphertextsReadPlan,
  personalSubscriptionCredentialValues,
  type PersonalSubscriptionAccountCiphertexts,
} from "./model-provider-account.service";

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

const refreshResponseSchema = object({
  access_token: string().min(1),
  expires_in: number().positive(),
});
const rejectedGrantSchema = object({ error: literal("invalid_grant") });

function accessTokenNeedsRefresh(tokenExpiresAt: Date | null): boolean {
  if (tokenExpiresAt === null) {
    return true;
  }
  const expiresAtSeconds = Math.floor(tokenExpiresAt.getTime() / 1000);
  const nowSeconds = Math.floor(nowDate().getTime() / 1000);
  return expiresAtSeconds <= nowSeconds + ANTIGRAVITY_TOKEN_REFRESH_BUFFER_SECS;
}

async function decryptAntigravitySecret(
  secret: { readonly name: string; readonly encryptedValue: string },
  featureSwitchContext: FeatureSwitchContext,
  signal: AbortSignal,
): Promise<string | undefined> {
  const values = await settle(
    personalSubscriptionCredentialValues([secret], featureSwitchContext),
    signal,
  );
  signal.throwIfAborted();
  if (!values.ok) {
    throw new SubscriptionCredentialDecryptionError(
      "antigravity",
      values.error,
    );
  }
  return values.value.get(secret.name);
}

/**
 * Exchange the stored refresh token for a fresh access token. Google keeps the
 * refresh token valid across refreshes, so the stored value is not rotated.
 */
async function refreshAccessToken(refreshToken: string, signal: AbortSignal) {
  const client = antigravityOAuthClient();
  if (!client) {
    throw new Error("Google AI sign-in is not configured");
  }
  const fetched = await settle(
    fetch(ANTIGRAVITY_TOKEN_URL, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        client_id: client.clientId,
        client_secret: client.clientSecret,
        grant_type: "refresh_token",
        refresh_token: refreshToken,
      }),
      signal,
    }),
    signal,
  );
  signal.throwIfAborted();
  if (!fetched.ok) {
    throw new AntigravityTokenRefreshError(
      "Google AI access token refresh request failed",
      { cause: fetched.error },
    );
  }
  const response = fetched.value;
  if (!response.ok) {
    if (response.status === 400) {
      const body = await settle(response.json(), signal);
      const rejected = rejectedGrantSchema.safeParse(
        body.ok ? body.value : null,
      );
      if (rejected.success) {
        return { ok: false, errorCode: rejected.data.error } as const;
      }
    }
    throw new AntigravityTokenRefreshError(
      `Google AI access token refresh failed with status ${response.status}`,
    );
  }
  const body = await settle(response.json(), signal);
  signal.throwIfAborted();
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
  return { ok: true, data: parsed.data } as const;
}

const readAntigravityAccountCiphertexts$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly accountId: string;
      readonly runId?: string;
    },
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

const markAntigravityGrantRejected$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly accountId: string;
      readonly runId?: string;
      readonly secret: {
        readonly name: string;
        readonly encryptedValue: string;
      };
      readonly errorCode: string;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly id: string;
    readonly disconnectedAt: Date | null;
  } | null> => {
    const db = set(writeDb$);
    // Match the grant that was rejected. Lock the account before its secret,
    // in the same order as reconnect, so usage writes cannot mask a rejection.
    const account = db.$with("rejected_google_grant_account").as(
      db
        .select({ id: modelProviderAccounts.id })
        .from(modelProviderAccounts)
        .where(
          and(
            eq(modelProviderAccounts.id, args.accountId),
            eq(modelProviderAccounts.orgId, args.orgId),
            eq(modelProviderAccounts.userId, args.userId),
            eq(modelProviderAccounts.type, "antigravity"),
            personalSubscriptionAccountAccessCondition(args.runId),
          ),
        )
        .for("no key update"),
    );
    const matchingGrant = db.$with("rejected_google_matching_grant").as(
      db
        .select({
          accountId: modelProviderAccountSecrets.modelProviderAccountId,
        })
        .from(modelProviderAccountSecrets)
        .innerJoin(
          account,
          eq(modelProviderAccountSecrets.modelProviderAccountId, account.id),
        )
        .where(
          and(
            eq(modelProviderAccountSecrets.name, args.secret.name),
            eq(
              modelProviderAccountSecrets.encryptedValue,
              args.secret.encryptedValue,
            ),
          ),
        )
        .for("share", { of: modelProviderAccountSecrets }),
    );
    const clearedAccessToken = db
      .$with("rejected_google_cleared_access_token")
      .as(
        db
          .delete(modelProviderAccountSecrets)
          .where(
            and(
              inArray(
                modelProviderAccountSecrets.modelProviderAccountId,
                db.select({ id: matchingGrant.accountId }).from(matchingGrant),
              ),
              eq(modelProviderAccountSecrets.name, ACCESS_TOKEN_SECRET),
            ),
          )
          .returning({ id: modelProviderAccountSecrets.id }),
      );
    const [marked] = await db
      .with(account, matchingGrant, clearedAccessToken)
      .update(modelProviderAccounts)
      .set({
        needsReconnect: true,
        lastRefreshErrorCode: args.errorCode,
        tokenExpiresAt: null,
        subscriptionUsageCache: null,
        subscriptionUsageCachedAt: null,
        updatedAt: nowDate(),
      })
      .where(
        and(
          inArray(
            modelProviderAccounts.id,
            db.select({ id: matchingGrant.accountId }).from(matchingGrant),
          ),
          sql`(${db.select({ count: count() }).from(clearedAccessToken)}) >= 0`,
        ),
      )
      .returning({
        id: modelProviderAccounts.id,
        disconnectedAt: modelProviderAccounts.disconnectedAt,
      });
    signal.throwIfAborted();
    return marked ?? null;
  },
);

const persistAntigravityAccessToken$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly accountId: string;
      readonly runId?: string;
      readonly refreshSecret: {
        readonly name: string;
        readonly encryptedValue: string;
      };
      readonly accessToken: string;
      readonly expiry: Date;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const encryptedAccessToken = await encryptStoredSecretValue(
      args.accessToken,
      args.featureSwitchContext,
    );
    signal.throwIfAborted();
    const db = set(writeDb$);
    const updatedAt = nowDate();
    // Lock account before secret in the same order as reconnect and rejection
    // so a stale refresh cannot overwrite a reconnected or revoked grant.
    const account = db.$with("refreshed_google_grant_account").as(
      db
        .select({ id: modelProviderAccounts.id })
        .from(modelProviderAccounts)
        .where(
          and(
            eq(modelProviderAccounts.id, args.accountId),
            eq(modelProviderAccounts.orgId, args.orgId),
            eq(modelProviderAccounts.userId, args.userId),
            eq(modelProviderAccounts.type, "antigravity"),
            eq(modelProviderAccounts.needsReconnect, false),
            personalSubscriptionAccountAccessCondition(args.runId),
          ),
        )
        .for("no key update"),
    );
    const matchingGrant = db.$with("refreshed_google_matching_grant").as(
      db
        .select({
          accountId: modelProviderAccountSecrets.modelProviderAccountId,
        })
        .from(modelProviderAccountSecrets)
        .innerJoin(
          account,
          eq(modelProviderAccountSecrets.modelProviderAccountId, account.id),
        )
        .where(
          and(
            eq(modelProviderAccountSecrets.name, args.refreshSecret.name),
            eq(
              modelProviderAccountSecrets.encryptedValue,
              args.refreshSecret.encryptedValue,
            ),
          ),
        )
        .for("share", { of: modelProviderAccountSecrets }),
    );
    const updatedAccount = db.$with("refreshed_google_account_expiry").as(
      db
        .update(modelProviderAccounts)
        .set({
          tokenExpiresAt: args.expiry,
          updatedAt,
        })
        .where(
          inArray(
            modelProviderAccounts.id,
            db.select({ id: matchingGrant.accountId }).from(matchingGrant),
          ),
        )
        .returning({
          id: modelProviderAccounts.id,
          updatedAt: modelProviderAccounts.updatedAt,
        }),
    );
    await db
      .with(account, matchingGrant, updatedAccount)
      .insert(modelProviderAccountSecrets)
      .select(
        sql`SELECT
          gen_random_uuid(),
          ${updatedAccount.id},
          ${ACCESS_TOKEN_SECRET},
          ${encryptedAccessToken},
          ${ACCESS_TOKEN_DESCRIPTION},
          ${updatedAccount.updatedAt},
          ${updatedAccount.updatedAt}
          FROM ${updatedAccount}`,
      )
      .onConflictDoUpdate({
        target: [
          modelProviderAccountSecrets.modelProviderAccountId,
          modelProviderAccountSecrets.name,
        ],
        set: {
          encryptedValue: sql`excluded.encrypted_value`,
          updatedAt: sql`excluded.updated_at`,
        },
      });
    signal.throwIfAborted();
  },
);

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

function antigravityAccountScope(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
  readonly runId?: string;
}): AntigravityAccountScope {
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
  if (args.forceRefresh === true) {
    return null;
  }
  const tokenExpiresAt = args.ciphertexts.account.tokenExpiresAt;
  const accessSecret = args.ciphertexts.secrets.find((row) => {
    return row.name === ACCESS_TOKEN_SECRET;
  });
  if (!accessSecret || accessTokenNeedsRefresh(tokenExpiresAt)) {
    return null;
  }
  const cachedAccessToken = await decryptAntigravitySecret(
    accessSecret,
    args.featureSwitchContext,
    signal,
  );
  if (!cachedAccessToken?.trim() || tokenExpiresAt === null) {
    return null;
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
  ): Promise<never> => {
    const marked = await set(markAntigravityGrantRejected$, args, signal);
    if (!marked) {
      const current = await set(
        readAntigravityAccountCiphertexts$,
        antigravityAccountScope(args),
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
      throw new AntigravityTokenRefreshError(
        "The Google AI account changed during token refresh",
      );
    }
    if (marked.disconnectedAt === null) {
      await publishPersonalModelProvidersChangedSafely(args.userId);
      signal.throwIfAborted();
    }
    throw new AntigravityAccountUnavailable(
      "reconnect_required",
      args.errorCode,
    );
  },
);

/**
 * Resolve a valid Google AI access token for the member's stored grant.
 * Reuses the KMS-encrypted access token persisted on the account until within
 * `ANTIGRAVITY_TOKEN_REFRESH_BUFFER_SECS` of expiry unless `forceRefresh` is set.
 */
export const refreshAntigravityAccessToken$ = command(
  async (
    { set },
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
      refreshSecret,
      args.featureSwitchContext,
      signal,
    );
    if (!refreshToken) {
      throw new AntigravityAccountUnavailable("missing");
    }
    const startedAt = nowDate().getTime();
    const refreshed = await refreshAccessToken(refreshToken, signal);
    signal.throwIfAborted();
    if (!refreshed.ok) {
      return await set(
        handleRejectedAntigravityGrant$,
        {
          ...scope,
          secret: refreshSecret,
          errorCode: refreshed.errorCode,
        },
        signal,
      );
    }
    const expiry = new Date(startedAt + refreshed.data.expires_in * 1000);
    await set(
      persistAntigravityAccessToken$,
      {
        ...scope,
        refreshSecret,
        accessToken: refreshed.data.access_token,
        expiry,
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    return {
      accessToken: refreshed.data.access_token,
      expiry,
      refreshed: true,
    };
  },
);
