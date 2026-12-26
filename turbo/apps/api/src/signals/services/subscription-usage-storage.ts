import { Buffer } from "node:buffer";
import { createHmac, hkdfSync, timingSafeEqual } from "node:crypto";
import {
  modelProviderAccounts,
  modelProviderSubscriptionUsage as usage,
} from "@okouai/db/schema/model-provider-account";
import {
  and,
  eq,
  isNotNull,
  isNull,
  ne,
  or,
  sql,
  type SQLWrapper,
} from "drizzle-orm";

import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { env, envSingleton } from "../../lib/env";

export type AccountRow = typeof modelProviderAccounts.$inferSelect;
type Usage = typeof usage.$inferSelect;

const CODEX_MEMBER_DIGEST_KEY_INFO = "okou-codex-member-identity-v1";

const getCodexMemberDigestKey = envSingleton((): Buffer => {
  const masterKey = Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex");
  return Buffer.from(
    hkdfSync("sha256", masterKey, "", CODEX_MEMBER_DIGEST_KEY_INFO, 32),
  );
});

export interface CodexMemberIdentity {
  readonly externalAccountId: string | null;
  readonly accountEmail: string | null;
}

export function codexMemberDigest(account: CodexMemberIdentity): string {
  const workspace = account.externalAccountId?.trim() || null;
  const email = account.accountEmail?.trim().toLowerCase() || null;
  return createHmac("sha256", getCodexMemberDigestKey())
    .update(JSON.stringify([workspace, email]), "utf8")
    .digest("hex");
}

export function matchesCodexMemberDigest(
  account: CodexMemberIdentity,
  expectedDigest: string | null | undefined,
): boolean {
  if (!expectedDigest) {
    return false;
  }
  const actual = Buffer.from(codexMemberDigest(account), "utf8");
  const expected = Buffer.from(expectedDigest, "utf8");
  return actual.length === expected.length && timingSafeEqual(actual, expected);
}

export function resetColumns() {
  return {
    subscriptionResetPeriod: usage.subscriptionResetPeriod,
    subscriptionNextResetAt: usage.subscriptionNextResetAt,
  };
}

export function summaryUsageColumns() {
  return {
    ...resetColumns(),
    sharedPlanType:
      sql`nullif(btrim(${usage.subscriptionUsageCache}->>'planType'), '')`
        .mapWith(nullableDriverValueDecoder(pgTextDecoder))
        .as("shared_plan_type"),
    sharedWorkspaceName:
      sql`nullif(btrim(${usage.subscriptionUsageCache}->>'workspaceName'), '')`
        .mapWith(nullableDriverValueDecoder(pgTextDecoder))
        .as("shared_workspace_name"),
  };
}

export function usageColumns() {
  return {
    subscriptionUsageCache: usage.subscriptionUsageCache,
    subscriptionUsageCachedAt: usage.subscriptionUsageCachedAt,
    ...resetColumns(),
  };
}

type ResetFields = Pick<Usage, keyof ReturnType<typeof resetColumns>>;
export interface SummaryUsageFields extends ResetFields {
  readonly sharedPlanType: string | null;
  readonly sharedWorkspaceName: string | null;
}
export type UsageRow = Pick<Usage, keyof ReturnType<typeof usageColumns>>;

// A reconnect can keep the same binding ID and workspace but change members.
export function unchangedCodexMember(
  account: Pick<AccountRow, "type" | "externalAccountId" | "accountEmail">,
) {
  if (account.type !== "codex-oauth-token") {
    return undefined;
  }
  return and(
    sql`${modelProviderAccounts.externalAccountId} is not distinct from ${account.externalAccountId}`,
    sql`${modelProviderAccounts.accountEmail} is not distinct from ${account.accountEmail}`,
  );
}

export function codexUsageKey(
  account: Pick<
    AccountRow,
    "id" | "type" | "externalAccountId" | "accountEmail"
  >,
) {
  const externalAccountId = account.externalAccountId?.trim();
  const email = account.accountEmail?.trim();
  return externalAccountId && email
    ? {
        type: account.type,
        externalAccountId,
        accountEmail: sql`lower(${email})`,
        bindingId: null,
      }
    : {
        type: account.type,
        externalAccountId: null,
        accountEmail: null,
        bindingId: account.id,
      };
}

interface BindingColumns {
  readonly id: SQLWrapper;
  readonly type: SQLWrapper;
  readonly externalAccountId: SQLWrapper;
  readonly accountEmail: SQLWrapper;
  readonly needsReconnect: SQLWrapper;
  readonly subscriptionUsageCache: SQLWrapper;
}

type IdentityColumns = Pick<
  BindingColumns,
  "id" | "type" | "externalAccountId" | "accountEmail"
>;

// Match String.trim() and the Org Admin reader. Plain btrim only removes spaces.
const trimChars =
  " \t\r\n\f\v\u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006" +
  "\u2007\u2008\u2009\u200a\u2028\u2029\u202f\u205f\u3000\ufeff";

function usageIdentity(account: IdentityColumns) {
  const workspace = sql`nullif(btrim(${account.externalAccountId}, ${trimChars}), '')`;
  const email = sql`nullif(lower(btrim(${account.accountEmail}, ${trimChars})), '')`;
  // A Codex workspace without a member cannot identify a shared balance.
  return {
    externalAccountId: sql`case
      when ${ne(account.type, "codex-oauth-token")} then nullif(btrim(${account.externalAccountId}), '')
      when ${isNotNull(email)} then ${workspace} end`,
    accountEmail: sql`case when ${eq(account.type, "codex-oauth-token")} and ${isNotNull(workspace)} then ${email} end`,
  };
}

// Only match a private row when the binding has no upstream identity.
export function usageForBinding(
  account: IdentityColumns = modelProviderAccounts,
) {
  const { externalAccountId, accountEmail } = usageIdentity(account);
  return and(
    eq(usage.type, account.type),
    or(
      and(
        eq(usage.externalAccountId, externalAccountId),
        or(
          eq(usage.accountEmail, accountEmail),
          and(isNull(usage.accountEmail), isNull(accountEmail)),
        ),
      ),
      and(isNull(externalAccountId), eq(usage.bindingId, account.id)),
    ),
  );
}

// Build the same named INSERT ... SELECT for a first heartbeat or report.
// Both select from an eligible, locked binding in the enclosing statement.
export function initialUsage(
  account: IdentityColumns,
  values: Pick<typeof usage.$inferInsert, keyof UsageRow>,
) {
  const { externalAccountId, accountEmail } = usageIdentity(account);
  return {
    id: sql`gen_random_uuid()`.as(usage.id.name),
    type: sql`${account.type}`.as(usage.type.name),
    externalAccountId: externalAccountId.as(usage.externalAccountId.name),
    accountEmail: accountEmail.as(usage.accountEmail.name),
    bindingId:
      sql`CASE WHEN ${isNull(externalAccountId)} THEN ${account.id} END`.as(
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
