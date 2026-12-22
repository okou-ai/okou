import {
  priorTaskReward,
  type TaskInvoicePayment,
} from "./invoice-task-receipt";
import { getStartedTaskPayments } from "@okouai/db/schema/get-started-task";
import { creditExpiresRecord } from "@okouai/db/schema/credit-expires-record";
import { orgMetadataCanonicalWrites } from "@okouai/db/operations/org-metadata-canonical-write";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { orgPlanEntitlementValues } from "./org-plan-entitlements.service";
import {
  grantAfterOverdraft,
  orgCreditExpirationOutcome,
  orgCreditExpirationOutcomeRow,
  orgCreditExpirationSql,
  pendingOrgCreditExpirationQuery,
  requireCompleteOrgCreditExpiration,
} from "./org-credit-expiration";

interface OrgCreditGrant {
  readonly orgId: string;
  readonly source: string;
  readonly stripeInvoiceId: string;
  readonly amount: number;
  readonly expiresAt: Date;
  readonly clearAutoRechargePending?: boolean;
  readonly expectedCustomerId?: string | undefined;
  readonly taskPayment?: TaskInvoicePayment | undefined;
}

/**
 * The unique grant identity and its wallet increment commit together, once,
 * after the existing wallet row lock, with no retry: the invoice is admitted by
 * INSERT … ON CONFLICT DO NOTHING (a replay is an idempotent no-op) and the
 * increment is atomic arithmetic. Expiration clears the cohort and clamps the
 * wallet, then checks a fresh statement snapshot when a lot changed. Remaining
 * expired credit throws OrgCreditExpirationConflict before commit and rolls
 * this operation back for its caller (Stripe redelivery / reconcile cycle).
 */
export const grantPurchasedOrgCredits$ = command(
  async (
    { set },
    grant: OrgCreditGrant,
    signal: AbortSignal,
  ): Promise<void> => {
    // eslint-disable-next-line api/no-db-transaction -- Billing atomicity: expiration clear/clamp, accepted invoice receipt and wallet increment must commit together or fully roll back; single-statement alternative: an initial CTE snapshot cannot preserve the fresh expired-remainder rejection before commit.
    await set(writeDb$).transaction(async (tx) => {
      const inserted = await tx
        .insert(orgMetadataCanonicalWrites)
        .values({ orgId: grant.orgId })
        .onConflictDoNothing();
      if (inserted.rowCount) {
        await tx
          .insert(orgPlanEntitlements)
          .values(
            orgPlanEntitlementValues(
              {
                orgId: grant.orgId,
                tier: "limited-free-1",
                source: "org_metadata_migration",
              },
              { stripeSubscriptionId: null, sourceMetadata: {} },
            ),
          )
          .onConflictDoNothing({ target: orgPlanEntitlements.orgId });
      }
      const at = nowDate();
      const [wallet] = await tx
        .select({
          credits: orgMetadata.credits,
          customerId: orgMetadata.stripeCustomerId,
        })
        .from(orgMetadata)
        .where(eq(orgMetadata.orgId, grant.orgId))
        .for("update");
      if (!wallet) {
        throw new Error("Missing organization credit wallet");
      }
      if (
        grant.expectedCustomerId &&
        wallet.customerId !== grant.expectedCustomerId
      ) {
        return;
      }
      if (
        grant.taskPayment &&
        (await tx.execute(priorTaskReward(grant.taskPayment))).rowCount
      ) {
        return;
      }
      const [existing] = await tx
        .select({ id: creditExpiresRecord.id })
        .from(creditExpiresRecord)
        .where(
          and(
            eq(creditExpiresRecord.orgId, grant.orgId),
            eq(creditExpiresRecord.stripeInvoiceId, grant.stripeInvoiceId),
          ),
        )
        .limit(1);
      const recordTaskPaymentReceipt = async () => {
        if (grant.taskPayment) {
          await tx
            .insert(getStartedTaskPayments)
            .values(grant.taskPayment.receipt)
            .onConflictDoNothing({ target: getStartedTaskPayments.invoiceId });
        }
      };
      if (existing) {
        await recordTaskPaymentReceipt();
        return;
      }
      const expiration = orgCreditExpirationOutcome(
        parseRawRows(
          orgCreditExpirationOutcomeRow,
          await tx.execute(orgCreditExpirationSql(grant.orgId, at)),
        ),
      );
      // A fresh statement snapshot: concurrent completion or extension can
      // leave no expired remainder even when not every selected lot cleared.
      const [remaining] =
        expiration.cleared === expiration.expected
          ? []
          : await tx
              .select()
              .from(pendingOrgCreditExpirationQuery(grant.orgId, at));
      requireCompleteOrgCreditExpiration(grant.orgId, expiration, remaining);
      // Clearing expired lots clamps the locked wallet to a nonnegative balance.
      const priorDebt =
        expiration.cleared > 0 ? 0 : Math.min(wallet.credits, 0);
      const receipt = await tx
        .insert(creditExpiresRecord)
        .values({
          orgId: grant.orgId,
          source: grant.source,
          stripeInvoiceId: grant.stripeInvoiceId,
          amount: grant.amount,
          ...grantAfterOverdraft(grant.amount, priorDebt),
          expiresAt: grant.expiresAt,
        })
        .onConflictDoNothing();
      if (!receipt.rowCount) {
        return;
      }
      await recordTaskPaymentReceipt();
      await tx
        .update(orgMetadata)
        .set({
          credits: sql`${orgMetadata.credits} + ${grant.amount}`,
          ...(grant.clearAutoRechargePending
            ? {
                autoRechargePendingAt: null,
                autoRechargeFailureCount: sql`CASE WHEN ${orgMetadata.autoRechargeEnabled} THEN 0 ELSE ${orgMetadata.autoRechargeFailureCount} END`,
              }
            : {}),
          updatedAt: at,
        })
        .where(eq(orgMetadata.orgId, grant.orgId));
      signal.throwIfAborted();
    });
    signal.throwIfAborted();
  },
);
