import {
  modelProviderAccounts,
  modelProviderSubscriptionUsage as usage,
} from "@okouai/db/schema/model-provider-account";
import { and, eq, isNull, ne, or, sql, type SQLWrapper } from "drizzle-orm";

export type AccountRow = typeof modelProviderAccounts.$inferSelect;
type Usage = typeof usage.$inferSelect;

export function resetColumns() {
  return {
    subscriptionResetPeriod: usage.subscriptionResetPeriod,
    subscriptionNextResetAt: usage.subscriptionNextResetAt,
  };
}

export function usageColumns() {
  return {
    subscriptionUsageCache: usage.subscriptionUsageCache,
    subscriptionUsageCachedAt: usage.subscriptionUsageCachedAt,
    ...resetColumns(),
  };
}

export type ResetFields = Pick<Usage, keyof ReturnType<typeof resetColumns>>;
export type UsageRow = Pick<Usage, keyof ReturnType<typeof usageColumns>>;

export function usageKey(
  account: Pick<AccountRow, "id" | "type" | "externalAccountId">,
) {
  const externalAccountId = account.externalAccountId?.trim() || null;
  return {
    type: account.type,
    externalAccountId,
    bindingId: externalAccountId ? null : account.id,
  };
}

interface BindingColumns {
  readonly id: SQLWrapper;
  readonly type: SQLWrapper;
  readonly externalAccountId: SQLWrapper;
  readonly needsReconnect: SQLWrapper;
  readonly subscriptionUsageCache: SQLWrapper;
}

type IdentityColumns = Pick<
  BindingColumns,
  "id" | "type" | "externalAccountId"
>;

function externalIdentity(account: IdentityColumns) {
  return sql`nullif(btrim(${account.externalAccountId}), '')`;
}

// Only match a private row when the binding has no upstream identity.
export function usageForBinding(
  account: IdentityColumns = modelProviderAccounts,
) {
  const identity = externalIdentity(account);
  return and(
    eq(usage.type, account.type),
    or(
      and(eq(usage.externalAccountId, identity), isNull(usage.accountEmail)),
      and(isNull(identity), eq(usage.bindingId, account.id)),
    ),
  );
}

// Build the same named INSERT ... SELECT for a first heartbeat or report.
// Both select from an eligible, locked binding in the enclosing statement.
export function initialUsage(
  account: IdentityColumns,
  values: Pick<typeof usage.$inferInsert, keyof UsageRow>,
) {
  const identity = externalIdentity(account);
  return {
    id: sql`gen_random_uuid()`.as(usage.id.name),
    type: sql`${account.type}`.as(usage.type.name),
    externalAccountId: identity.as(usage.externalAccountId.name),
    accountEmail: sql`NULL`.as(usage.accountEmail.name),
    bindingId: sql`CASE WHEN ${identity} IS NULL THEN ${account.id} END`.as(
      usage.bindingId.name,
    ),
    subscriptionUsageCache:
      sql`${sql.param(values.subscriptionUsageCache, usage.subscriptionUsageCache)}::jsonb`.as(
        usage.subscriptionUsageCache.name,
      ),
    subscriptionUsageCachedAt:
      sql`${sql.param(values.subscriptionUsageCachedAt ?? null, usage.subscriptionUsageCachedAt)}`.as(
        usage.subscriptionUsageCachedAt.name,
      ),
    subscriptionResetPeriod: sql`${values.subscriptionResetPeriod ?? null}`.as(
      usage.subscriptionResetPeriod.name,
    ),
    subscriptionNextResetAt:
      sql`${sql.param(values.subscriptionNextResetAt ?? null, usage.subscriptionNextResetAt)}`.as(
        usage.subscriptionNextResetAt.name,
      ),
    invalidatedAt: sql`NULL`.as(usage.invalidatedAt.name),
  };
}

// An imported auth.json contains a caller-supplied workspace claim. Keep
// quota and reset metadata hidden until that binding has authenticated.
export function visibleUsage(account: BindingColumns = modelProviderAccounts) {
  return and(
    usageForBinding(account),
    eq(account.needsReconnect, false),
    or(
      ne(account.type, "codex-oauth-token"),
      sql`${account.subscriptionUsageCache}->>'codexWorkspaceConfirmed' = 'true'`,
    ),
  );
}
