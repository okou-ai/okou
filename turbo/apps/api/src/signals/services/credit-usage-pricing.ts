import type { billingRunAttribution } from "@okouai/db/runtime/billing-run-attribution";
import { isAutoRunPreset } from "@okouai/core/auto-run-model";
import { usagePricing } from "@okouai/db/runtime/usage-pricing";
import { logger } from "../../lib/log";
import { usageUnderbillingFields } from "../usage-underbilling";
import type { CreditLowBalanceAlertArgs } from "./credit-low-balance-threshold";
import { findUsagePricing, usagePricingByKey } from "./built-in-route-pricing";
import { isPlatformPaidPolicy } from "./platform-paid-run.service";

const L = logger("CreditUsage");

export interface SettlementWorkObservation {
  readonly lockWaitMs: number;
  readonly settlementWorkMs: number;
  readonly transactionDurationMs?: number;
  readonly pendingEvents: number;
  readonly pricingRows: number;
  readonly affectedUsers: number;
  readonly grantRows: number;
  readonly expiredRows: number;
  readonly expiryRows: number;
}

export interface ProcessOrgUsageEventsResult {
  readonly sharedCreditsCharged: number;
  readonly runIds: readonly string[];
  readonly lowBalanceAlert: CreditLowBalanceAlertArgs | null;
  readonly work: SettlementWorkObservation;
}

export interface UsageEventRecord {
  readonly id: string;
  readonly runId: string | null;
  readonly creditChargePolicy?: typeof billingRunAttribution.$inferSelect.creditChargePolicy;
  readonly billingAnchorAt: Date | null;
  readonly idempotencyKey: string;
  readonly userId: string;
  readonly kind: string;
  readonly provider: string;
  readonly category: string;
  readonly quantity: number;
  readonly createdAt: Date;
}
type UsagePricingRecord = typeof usagePricing.$inferSelect;
type UsageEventBillingError = "missing_pricing" | "fallback_pricing" | null;

export interface PricedUsageEvent {
  readonly record: UsageEventRecord;
  readonly grossCredits: number;
  readonly billingError: UsageEventBillingError;
}

export function priceUsageEvents(
  records: readonly UsageEventRecord[],
  pricingRecords: readonly UsagePricingRecord[],
  orgId: string,
  reportErrors = true,
): PricedUsageEvent[] {
  const pricingByKey = usagePricingByKey(pricingRecords);
  const pricedEvents: PricedUsageEvent[] = [];
  for (const record of records) {
    // Data Router has already priced these credits; the main wallet settles 1:1.
    if (
      record.kind === "data-search" &&
      record.provider === "data-router" &&
      record.category === "credits"
    ) {
      pricedEvents.push({
        record,
        grossCredits: record.quantity,
        billingError: null,
      });
      continue;
    }
    const lookup = findUsagePricing(
      pricingByKey,
      record.kind,
      record.provider,
      record.category,
    );

    if (!lookup) {
      // Canonical Auto observations must remain pending rather than settle free.
      // Restoring authoritative runtime-key prices lets normal settlement retry.
      if (record.kind === "model" && isAutoRunPreset(record.provider)) {
        throw new Error(
          `Missing captured runtime pricing: ${record.provider} ${record.category}`,
        );
      }
      if (reportErrors) {
        L.error("Missing usage_pricing — priced at zero credits", {
          ...(record.quantity > 0 &&
            !isPlatformPaidPolicy(record.creditChargePolicy) &&
            usageUnderbillingFields("missing_pricing", "confirmed")),
          orgId,
          runId: record.runId,
          idempotencyKey: record.idempotencyKey,
          userId: record.userId,
          kind: record.kind,
          provider: record.provider,
          category: record.category,
          quantity: record.quantity,
        });
      }
      pricedEvents.push({
        record,
        grossCredits: 0,
        billingError: "missing_pricing",
      });
      continue;
    }

    const { pricing, exact } = lookup;
    if (!exact && reportErrors) {
      L.error("Missing usage_pricing — using fallback rate", {
        ...(record.quantity > 0 &&
          !isPlatformPaidPolicy(record.creditChargePolicy) &&
          usageUnderbillingFields("fallback_pricing", "risk")),
        orgId,
        runId: record.runId,
        idempotencyKey: record.idempotencyKey,
        userId: record.userId,
        kind: record.kind,
        provider: record.provider,
        category: record.category,
        quantity: record.quantity,
        fallbackUnitPrice: pricing.unitPrice,
      });
    }

    pricedEvents.push({
      record,
      grossCredits: Math.ceil(
        (record.quantity * pricing.unitPrice) / pricing.unitSize,
      ),
      billingError: exact ? null : "fallback_pricing",
    });
  }
  return pricedEvents;
}
