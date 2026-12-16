import {
  usageSnapshotCondition,
  type PendingUsageSnapshot,
} from "./credit-usage-batch";
import { orgMetadataCanonicalWrites } from "@okouai/db/operations/org-metadata-canonical-write";
import { creditExpiresRecord } from "@okouai/db/schema/credit-expires-record";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import { usagePackCreditGrants } from "@okouai/db/schema/usage-pack-credit-grant";
import { and, eq, sql } from "drizzle-orm";
import { orgTierSchema } from "@okouai/api-contracts/contracts/orgs";
import { orgPlanEntitlementValues } from "./org-plan-entitlements.service";
import { LOW_CREDIT_EMAIL_ALERT_THRESHOLD_CREDITS } from "./credit-low-balance-threshold";
import type {
  PricedUsageEvent,
  ProcessOrgUsageEventsResult,
  SettledUsageThreadTarget,
  SettlementWorkObservation,
} from "./credit-usage-pricing";

function initialSettlementObservation(): SettlementWorkObservation {
  return {
    lockWaitMs: 0,
    settlementWorkMs: 0,
    pendingEvents: 0,
    pricingRows: 0,
    affectedUsers: 0,
    grantRows: 0,
    expiredRows: 0,
    expiryRows: 0,
  };
}

export function settlementObservation(pricingRows: number) {
  return {
    startedAt: performance.now(),
    work: { ...initialSettlementObservation(), pricingRows },
  };
}

export function planUsageCharges(events: readonly PricedUsageEvent[]) {
  const byUser = new Map<string, number>();
  const outcomes = events.map((event) => {
    const creditsCharged = event.grossCredits;
    byUser.set(
      event.record.userId,
      (byUser.get(event.record.userId) ?? 0) + creditsCharged,
    );
    return {
      id: event.record.id,
      creditsCharged,
      billingError: event.billingError,
    };
  });
  return { byUser, outcomes };
}

function settlementSource(plan: ReturnType<typeof planUsageCharges>) {
  return sql`unnest(${sql.param(
    plan.outcomes.map((outcome) => {
      return outcome.id;
    }),
  )}::uuid[],
    ${sql.param(
      plan.outcomes.map((outcome) => {
        return outcome.creditsCharged;
      }),
    )}::bigint[],
    ${sql.param(
      plan.outcomes.map((outcome) => {
        return outcome.billingError;
      }),
    )}::varchar(50)[]) AS settlement(id, credits_charged, billing_error)`;
}

export function settledEventsSql(
  plan: ReturnType<typeof planUsageCharges>,
  at: Date,
) {
  return sql`UPDATE ${usageEvent}
    SET credits_charged = settlement.credits_charged,
        status = 'processed',
        processed_at = ${sql.param(at, usageEvent.processedAt)},
        billing_error = settlement.billing_error
    FROM ${settlementSource(plan)}
    WHERE ${usageEvent.id} = settlement.id`;
}

/**
 * Free Official usage has no cash, grant, expiry-lot or debt effect, so one
 * statement claims and settles it. Every prepared event must still be pending
 * when locked; otherwise nothing is written and the whole batch stays pending
 * for the next settlement cycle, like a rolled-back paid claim.
 */
export function freeUsageSettlementSql(
  orgId: string,
  snapshots: readonly PendingUsageSnapshot[],
  plan: ReturnType<typeof planUsageCharges>,
  at: Date,
) {
  return sql`WITH claimable AS (
      SELECT ${usageEvent.id} AS id FROM ${usageEvent}
      WHERE ${claimUsageWhere(orgId, snapshots)}
      FOR UPDATE
    ), complete AS (
      SELECT count(*) = ${snapshots.length} AS claimed FROM claimable
    )
    UPDATE ${usageEvent}
    SET credits_charged = settlement.credits_charged,
        status = 'processed',
        processed_at = ${sql.param(at, usageEvent.processedAt)},
        billing_error = settlement.billing_error
    FROM ${settlementSource(plan)}, complete
    WHERE ${usageEvent.id} = settlement.id
      AND ${usageEvent.id} IN (SELECT id FROM claimable)
      AND complete.claimed`;
}

export interface ConditionalDeduction {
  readonly id: string;
  readonly amount: number;
}

export function planMemberGrantDeductions(
  charges: ReadonlyMap<string, number>,
  grants: readonly {
    id: string;
    userId: string;
    remainingAmount: number;
  }[],
) {
  const remaining = new Map(charges);
  const updates: ConditionalDeduction[] = [];
  for (const grant of grants) {
    const charge = remaining.get(grant.userId) ?? 0;
    if (charge <= 0) {
      continue;
    }
    const amount = Math.min(charge, grant.remainingAmount);
    updates.push({ id: grant.id, amount });
    remaining.set(grant.userId, charge - amount);
  }
  return {
    updates,
    work: { affectedUsers: charges.size, grantRows: grants.length },
    sharedCredits: [...remaining.values()].reduce((total, charge) => {
      return total + charge;
    }, 0),
  };
}

function deductionSource(updates: readonly ConditionalDeduction[]) {
  return sql`unnest(${sql.param(
    updates.map((update) => {
      return update.id;
    }),
  )}::uuid[], ${sql.param(
    updates.map((update) => {
      return update.amount;
    }),
  )}::bigint[]) AS deduction(id, amount)`;
}

/** The locked grant balance covers this deduction; reject any violated invariant. */
export function memberGrantDeductionsSql(
  updates: readonly ConditionalDeduction[],
) {
  return sql`UPDATE ${usagePackCreditGrants} SET remaining_amount = remaining_amount - deduction.amount
    FROM ${deductionSource(updates)}
    WHERE ${usagePackCreditGrants.id} = deduction.id
      AND ${usagePackCreditGrants.remainingAmount} >= deduction.amount`;
}

export function planExpiryLotDeductions(
  lots: readonly {
    id: string;
    remaining: number;
    expiresAt: Date;
  }[],
  amount: number,
  at: Date,
) {
  let left = amount;
  let expired = 0;
  let expiredRows = 0;
  let expiryRows = 0;
  const updates: ConditionalDeduction[] = [];
  for (const lot of lots) {
    if (lot.expiresAt <= at) {
      expired += lot.remaining;
      expiredRows += 1;
      updates.push({ id: lot.id, amount: lot.remaining });
    } else {
      expiryRows += 1;
      if (left <= 0) {
        continue;
      }
      const deduction = Math.min(left, lot.remaining);
      updates.push({ id: lot.id, amount: deduction });
      left -= deduction;
    }
  }
  return { updates, expired, expiredRows, expiryRows };
}

/** Apply the organization expiry-lot split; only the wallet can carry debt. */
export function expiryLotDeductionsSql(
  updates: readonly ConditionalDeduction[],
) {
  return sql`UPDATE ${creditExpiresRecord} SET remaining = remaining - deduction.amount
    FROM ${deductionSource(updates)}
    WHERE ${creditExpiresRecord.id} = deduction.id`;
}

/** A missing target is a billing bug; a changed balance is not. */
export function requireConditionalDeductions(
  kind: "grant" | "expiry lot",
  planned: readonly unknown[],
  updated: number | null,
) {
  if (updated !== planned.length) {
    throw new Error(`Usage ${kind} disappeared before its deduction`);
  }
}

export function settlementBalanceValue(amount: number, expired: number) {
  // Preserve debt when nothing expired; expiry alone clamps the available
  // balance before the new charge, matching the existing wallet contract.
  const before =
    expired > 0
      ? sql`GREATEST(${orgMetadata.credits} - ${expired}, 0)`
      : sql`${orgMetadata.credits}`;
  return sql`${before} - ${amount}`;
}

export function settlementDefaultPlan(
  metadata: { readonly orgId: string; readonly tier: string } | undefined,
) {
  if (!metadata) {
    return null;
  }
  const tier = orgTierSchema.safeParse(metadata.tier);
  return tier.success
    ? orgPlanEntitlementValues(
        {
          orgId: metadata.orgId,
          tier: tier.data,
          source: "org_metadata_migration",
        },
        { stripeSubscriptionId: null, sourceMetadata: {} },
      )
    : null;
}

function settledThreadTargets(
  events: readonly PricedUsageEvent[],
): readonly SettledUsageThreadTarget[] {
  const byKey = new Map<string, SettledUsageThreadTarget>();
  for (const event of events) {
    const threadId = event.record.threadId;
    if (!threadId) {
      continue;
    }
    const key = `${event.record.userId}:${threadId}`;
    if (!byKey.has(key)) {
      byKey.set(key, { userId: event.record.userId, threadId });
    }
  }
  return [...byKey.values()];
}

export function settlementReceipt(
  orgId: string,
  events: readonly PricedUsageEvent[],
  args: {
    readonly amount: number;
    readonly afterCredits: number;
    readonly work: SettlementWorkObservation;
  },
): ProcessOrgUsageEventsResult {
  const threshold = LOW_CREDIT_EMAIL_ALERT_THRESHOLD_CREDITS;
  // The debit is one atomic statement: after = max(before - expired, 0) -
  // amount when lots expired, otherwise before - amount. Its own result
  // therefore yields the available balance it debited, max(before - expired,
  // 0), without reading the wallet row earlier in the transaction.
  const availableBefore = Math.max(args.afterCredits + args.amount, 0);
  return {
    chargedRunIds: [
      ...new Set(
        events.flatMap(({ record, grossCredits }) => {
          return grossCredits > 0 && record.runId ? [record.runId] : [];
        }),
      ),
    ],
    sharedCreditsCharged: args.amount,
    threadTargets: settledThreadTargets(events),
    lowBalanceAlert:
      args.amount > 0 &&
      availableBefore > threshold &&
      args.afterCredits <= threshold
        ? {
            orgId,
            remainingCredits: args.afterCredits,
            thresholdCredits: threshold,
          }
        : null,
    work: args.work,
  };
}

export function settlementDebitValues(
  amount: number,
  expired: number,
  at: Date,
) {
  return { credits: settlementBalanceValue(amount, expired), updatedAt: at };
}

export function completeSettlementReceipt(
  result: ProcessOrgUsageEventsResult,
  startedAt: number,
) {
  const durationMs = Math.round(performance.now() - startedAt);
  return {
    ...result,
    work: {
      ...result.work,
      settlementWorkMs: durationMs,
      transactionDurationMs: durationMs,
    },
  };
}

/**
 * Only pending usage can be claimed. The claim and all debits share one
 * transaction, so rollback releases the claim and concurrent callers never
 * charge a processed event again.
 */
export function claimUsageWhere(
  orgId: string,
  snapshots: readonly PendingUsageSnapshot[],
) {
  return and(
    usageSnapshotCondition(snapshots),
    eq(usageEvent.orgId, orgId),
    eq(usageEvent.status, "pending"),
  );
}

export function orgDebitPlan(
  orgId: string,
  amount: number,
  expired: number,
  at: Date,
) {
  return {
    values: { orgId, credits: -amount },
    conflict: {
      target: orgMetadataCanonicalWrites.orgId,
      set: settlementDebitValues(amount, expired, at),
    },
  };
}

export function emptySettlementReceipt(
  work: SettlementWorkObservation,
): ProcessOrgUsageEventsResult {
  return {
    chargedRunIds: [],
    sharedCreditsCharged: 0,
    threadTargets: [],
    lowBalanceAlert: null,
    work,
  };
}
