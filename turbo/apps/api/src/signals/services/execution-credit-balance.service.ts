import { creditExpiresRecord } from "@okouai/db/schema/credit-expires-record";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { usagePackCreditGrants } from "@okouai/db/schema/usage-pack-credit-grant";
import {
  and,
  eq,
  exists,
  gt,
  lte,
  or,
  sql,
  sum,
  type SQLWrapper,
} from "drizzle-orm";
import type { QueryBuilder } from "drizzle-orm/pg-core";
import {
  nullableDriverValueDecoder,
  pgInt8ToSafeIntegerDecoder,
} from "../../lib/db-structured-result";
import type { RunOrgMetadata } from "./model-bootstrap.service";

export interface ExecutionCreditBalance {
  readonly spendableCredits: number;
  readonly usagePackCredits: number;
}

export function hasSpendableCredits(
  balance: ExecutionCreditBalance | null,
): boolean {
  return (
    balance !== null &&
    (balance.usagePackCredits > 0 || balance.spendableCredits > 0)
  );
}

interface ExecutionCreditOwner {
  readonly orgId: string | SQLWrapper;
  readonly userId: string | SQLWrapper;
}

/** Pure query definitions; the owning computed executes both reads. */
export function executionCreditQueries(owner: ExecutionCreditOwner, at: Date) {
  return {
    expired: {
      fields: {
        total: sum(creditExpiresRecord.remaining).mapWith(
          nullableDriverValueDecoder(pgInt8ToSafeIntegerDecoder),
        ),
      },
      where: and(
        eq(creditExpiresRecord.orgId, owner.orgId),
        lte(creditExpiresRecord.expiresAt, at),
        gt(creditExpiresRecord.remaining, 0),
      ),
    },
    pack: {
      fields: {
        total: sum(usagePackCreditGrants.remainingAmount).mapWith(
          nullableDriverValueDecoder(pgInt8ToSafeIntegerDecoder),
        ),
      },
      where: and(
        eq(usagePackCreditGrants.orgId, owner.orgId),
        eq(usagePackCreditGrants.userId, owner.userId),
        gt(usagePackCreditGrants.remainingAmount, 0),
        gt(usagePackCreditGrants.expiresAt, at),
      ),
    },
  };
}

/** Match Run admission for both a known event owner and a correlated schedule owner. */
export function executionHasCreditsSql(
  db: QueryBuilder,
  owner: ExecutionCreditOwner,
  at: Date,
) {
  const { expired, pack } = executionCreditQueries(owner, at);
  const expiredTotal = db
    .select(expired.fields)
    .from(creditExpiresRecord)
    .where(expired.where);
  const memberPack = db
    .select({ id: usagePackCreditGrants.id })
    .from(usagePackCreditGrants)
    .where(pack.where);
  return exists(
    db
      .select({ id: orgMetadata.orgId })
      .from(orgMetadata)
      .where(
        and(
          eq(orgMetadata.orgId, owner.orgId),
          or(
            sql`CASE WHEN ${orgMetadata.credits} > 0
          THEN ${orgMetadata.credits} > COALESCE((${expiredTotal}), 0)
          ELSE false END`,
            exists(memberPack),
          ),
        ),
      ),
  );
}

export function executionCreditBalance(
  org: RunOrgMetadata | null,
  expiredCredits: number,
  usagePackCredits: number,
): ExecutionCreditBalance | null {
  if (org && !Number.isSafeInteger(org.credits)) {
    throw new Error("Credit snapshot exceeds safe integer precision");
  }
  return org
    ? { spendableCredits: org.credits - expiredCredits, usagePackCredits }
    : null;
}
