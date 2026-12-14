import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
} from "@okouai/db/schema/model-provider-account";
import { command, computed } from "ccstate";
import {
  and,
  count,
  eq,
  gte,
  inArray,
  notExists,
  sql,
  type AnyColumn,
  type QueryPromise,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";

import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { settleIncludingAbort } from "../utils";
import { encryptStoredSecretValue } from "./crypto.utils";
import {
  personalSubscriptionAccountAccessCondition,
  type PersonalSubscriptionProviderType,
} from "./model-provider-account.service";

// Each HTTP request has its own store. A Google credential read or renewal can
// finish alongside another account's quota. Start only one lazy Drizzle
// statement at a time, leaving provider and KMS calls outside this sequence.
export const runSubscriptionQuery$ = computed(() => {
  let previous: Promise<unknown> = Promise.resolve();
  return <T>(query: QueryPromise<T>, signal: AbortSignal): Promise<T> => {
    const result = (async () => {
      await previous;
      signal.throwIfAborted();
      return await query.execute();
    })();
    // The caller receives the original rejection. A different account only
    // needs to wait for this statement to finish.
    previous = settleIncludingAbort(result);
    return result;
  };
});

export interface PersonalSubscriptionRefreshScope {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
  readonly type: PersonalSubscriptionProviderType;
  readonly runId?: string;
}

export interface ExpectedRefreshSecret {
  readonly name: string;
  readonly encryptedValue: string;
}

export interface PersonalSubscriptionSecretWrite {
  readonly name: string;
  readonly value: string;
  readonly description: string;
}

export interface PersonalSubscriptionMutationReceipt {
  readonly id: string;
  readonly disconnectedAt: Date | null;
}

export interface PersonalSubscriptionRefreshUsageCacheUpdate {
  readonly kind: "clear-codex-auth-recovery";
  readonly earlyRefreshRetryAfterMs?: number;
}

interface EncryptedPersonalSubscriptionSecretWrite {
  readonly name: string;
  readonly encryptedValue: string;
  readonly description: string;
}

async function encryptPersonalSubscriptionSecretWrites(
  secretWrites: readonly PersonalSubscriptionSecretWrite[],
  featureSwitchContext: FeatureSwitchContext,
  signal: AbortSignal,
): Promise<readonly EncryptedPersonalSubscriptionSecretWrite[]> {
  if (secretWrites.length === 0) {
    throw new Error(
      "Personal subscription refresh persistence requires at least one secret write",
    );
  }
  const encryptedWrites: EncryptedPersonalSubscriptionSecretWrite[] = [];
  for (const secretWrite of secretWrites) {
    const encryptedValue = await encryptStoredSecretValue(
      secretWrite.value,
      featureSwitchContext,
    );
    signal.throwIfAborted();
    encryptedWrites.push({
      name: secretWrite.name,
      encryptedValue,
      description: secretWrite.description,
    });
  }
  return encryptedWrites;
}

function grantAccountCondition(
  args: PersonalSubscriptionRefreshScope & {
    readonly requireNotNeedsReconnect?: boolean;
  },
) {
  return and(
    eq(modelProviderAccounts.id, args.accountId),
    eq(modelProviderAccounts.orgId, args.orgId),
    eq(modelProviderAccounts.userId, args.userId),
    eq(modelProviderAccounts.type, args.type),
    ...(args.requireNotNeedsReconnect === true
      ? [eq(modelProviderAccounts.needsReconnect, false)]
      : []),
    personalSubscriptionAccountAccessCondition(args.runId),
  );
}

function matchingRefreshSecretCondition(expected: ExpectedRefreshSecret) {
  return and(
    eq(modelProviderAccountSecrets.name, expected.name),
    eq(modelProviderAccountSecrets.encryptedValue, expected.encryptedValue),
  );
}

function missingRefreshSecretCondition(
  accountIdColumn: AnyColumn,
  refreshSecretName: string,
) {
  return notExists(
    new QueryBuilder()
      .select({ id: modelProviderAccountSecrets.id })
      .from(modelProviderAccountSecrets)
      .where(
        and(
          eq(
            modelProviderAccountSecrets.modelProviderAccountId,
            accountIdColumn,
          ),
          eq(modelProviderAccountSecrets.name, refreshSecretName),
        ),
      ),
  );
}

function encryptedSecretValuesSql(
  encryptedWrites: readonly EncryptedPersonalSubscriptionSecretWrite[],
) {
  const valueRows = encryptedWrites.map((secret) => {
    return sql`(${secret.name}, ${secret.encryptedValue}, ${secret.description})`;
  });
  return sql.join(valueRows, sql`, `);
}

function refreshedSubscriptionUsageCacheSql(
  update: PersonalSubscriptionRefreshUsageCacheUpdate | undefined,
) {
  if (!update) {
    return undefined;
  }
  const cache = modelProviderAccounts.subscriptionUsageCache;
  if (update.earlyRefreshRetryAfterMs !== undefined) {
    return sql`(coalesce(${cache}, '{}'::jsonb) - ARRAY['pendingRead', 'codexAuthRetryAfterMs', 'codexRefreshRequestedAtMs']::text[]) || ${sql.param({ codexEarlyRefreshRetryAfterMs: update.earlyRefreshRetryAfterMs }, cache)}::jsonb`;
  }
  return sql`CASE WHEN ${cache} IS NULL THEN NULL ELSE nullif(${cache} - ARRAY['pendingRead', 'codexAuthRetryAfterMs', 'codexRefreshRequestedAtMs', 'codexEarlyRefreshRetryAfterMs']::text[], '{}'::jsonb) END`;
}

/**
 * Atomically persist refreshed personal-subscription secret rows and account
 * expiry only when the stored refresh grant still matches the ciphertext used
 * for the upstream exchange. Locks `model_provider_accounts` before
 * `model_provider_account_secrets` (same order as reconnect) so an in-flight
 * refresh cannot clobber a concurrent reconnect or rotated refresh token.
 */
export const persistPersonalSubscriptionRefresh$ = command(
  async (
    { get, set },
    args: PersonalSubscriptionRefreshScope & {
      readonly expectedRefreshSecret: ExpectedRefreshSecret;
      readonly requireNotNeedsReconnect?: boolean;
      readonly clearReconnectState?: boolean;
      readonly tokenExpiresAt: Date;
      readonly secretWrites: readonly PersonalSubscriptionSecretWrite[];
      readonly subscriptionUsageCacheUpdate?: PersonalSubscriptionRefreshUsageCacheUpdate;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<PersonalSubscriptionMutationReceipt | null> => {
    const encryptedWrites = await encryptPersonalSubscriptionSecretWrites(
      args.secretWrites,
      args.featureSwitchContext,
      signal,
    );
    signal.throwIfAborted();

    const db = set(writeDb$);
    const account = db
      .$with("refreshed_subscription_grant_account")
      .as(
        db
          .select({ id: modelProviderAccounts.id })
          .from(modelProviderAccounts)
          .where(grantAccountCondition(args))
          .for("no key update"),
      );
    const matchingGrant = db
      .$with("refreshed_subscription_matching_grant")
      .as(
        db
          .select({ accountId: account.id })
          .from(modelProviderAccountSecrets)
          .innerJoin(
            account,
            eq(modelProviderAccountSecrets.modelProviderAccountId, account.id),
          )
          .where(matchingRefreshSecretCondition(args.expectedRefreshSecret))
          .for("share", { of: modelProviderAccountSecrets }),
      );
    const subscriptionUsageCacheSql = refreshedSubscriptionUsageCacheSql(
      args.subscriptionUsageCacheUpdate,
    );
    const updatedAccount = db.$with("refreshed_subscription_account").as(
      db
        .update(modelProviderAccounts)
        .set({
          tokenExpiresAt: args.tokenExpiresAt,
          ...(args.clearReconnectState === true
            ? { needsReconnect: false, lastRefreshErrorCode: null }
            : {}),
          ...(subscriptionUsageCacheSql
            ? { subscriptionUsageCache: subscriptionUsageCacheSql }
            : {}),
          updatedAt: nowDate(),
        })
        .where(
          inArray(
            modelProviderAccounts.id,
            db.select({ id: matchingGrant.accountId }).from(matchingGrant),
          ),
        )
        .returning({
          id: modelProviderAccounts.id,
          disconnectedAt: modelProviderAccounts.disconnectedAt,
          updatedAt: modelProviderAccounts.updatedAt,
        }),
    );
    const upsertedSecrets = db.$with("refreshed_subscription_secrets").as(
      db
        .insert(modelProviderAccountSecrets)
        .select(
          sql`SELECT
            gen_random_uuid(),
            ${updatedAccount.id},
            published.name,
            published.encrypted_value,
            published.description,
            ${updatedAccount.updatedAt},
            ${updatedAccount.updatedAt}
            FROM ${updatedAccount}
            CROSS JOIN (VALUES ${encryptedSecretValuesSql(encryptedWrites)}) AS published(name, encrypted_value, description)`,
        )
        .onConflictDoUpdate({
          target: [
            modelProviderAccountSecrets.modelProviderAccountId,
            modelProviderAccountSecrets.name,
          ],
          set: {
            encryptedValue: sql`excluded.encrypted_value`,
            description: sql`excluded.description`,
            updatedAt: sql`excluded.updated_at`,
          },
        })
        .returning({ id: modelProviderAccountSecrets.id }),
    );
    const persist = db
      .with(account, matchingGrant, updatedAccount, upsertedSecrets)
      .select({
        id: updatedAccount.id,
        disconnectedAt: updatedAccount.disconnectedAt,
      })
      .from(updatedAccount)
      .where(gte(db.select({ count: count() }).from(upsertedSecrets), 0));
    const [persisted] = await get(runSubscriptionQuery$)(persist, signal);
    signal.throwIfAborted();
    return persisted ?? null;
  },
);

/**
 * Atomically mark a personal-subscription account as needing reconnect and
 * remove its stale cached access token only when the stored refresh grant
 * still matches the rejected grant (or remains absent when marking a missing
 * refresh token).
 */
export const markPersonalSubscriptionGrantRejected$ = command(
  async (
    { get, set },
    args: PersonalSubscriptionRefreshScope & {
      readonly refreshSecretName: string;
      readonly expectedRefreshSecretEncryptedValue: string | null;
      readonly accessTokenSecretName: string;
      readonly errorCode: string | null;
    },
    signal: AbortSignal,
  ): Promise<PersonalSubscriptionMutationReceipt | null> => {
    const db = set(writeDb$);
    const account = db
      .$with("rejected_subscription_grant_account")
      .as(
        db
          .select({ id: modelProviderAccounts.id })
          .from(modelProviderAccounts)
          .where(grantAccountCondition(args))
          .for("no key update"),
      );
    const matchingGrant =
      args.expectedRefreshSecretEncryptedValue === null
        ? db
            .$with("rejected_subscription_matching_grant")
            .as(
              db
                .select({ accountId: account.id })
                .from(account)
                .where(
                  missingRefreshSecretCondition(
                    account.id,
                    args.refreshSecretName,
                  ),
                ),
            )
        : db.$with("rejected_subscription_matching_grant").as(
            db
              .select({ accountId: account.id })
              .from(modelProviderAccountSecrets)
              .innerJoin(
                account,
                eq(
                  modelProviderAccountSecrets.modelProviderAccountId,
                  account.id,
                ),
              )
              .where(
                matchingRefreshSecretCondition({
                  name: args.refreshSecretName,
                  encryptedValue: args.expectedRefreshSecretEncryptedValue,
                }),
              )
              .for("share", { of: modelProviderAccountSecrets }),
          );
    const clearedAccessToken = db
      .$with("rejected_subscription_cleared_access_token")
      .as(
        db
          .delete(modelProviderAccountSecrets)
          .where(
            and(
              inArray(
                modelProviderAccountSecrets.modelProviderAccountId,
                db.select({ id: matchingGrant.accountId }).from(matchingGrant),
              ),
              eq(modelProviderAccountSecrets.name, args.accessTokenSecretName),
            ),
          )
          .returning({ id: modelProviderAccountSecrets.id }),
      );
    const rejectGrant = db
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
          gte(db.select({ count: count() }).from(clearedAccessToken), 0),
        ),
      )
      .returning({
        id: modelProviderAccounts.id,
        disconnectedAt: modelProviderAccounts.disconnectedAt,
      });
    const [marked] = await get(runSubscriptionQuery$)(rejectGrant, signal);
    signal.throwIfAborted();
    return marked ?? null;
  },
);
