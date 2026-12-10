import { priceUsageEvents } from "./credit-usage-pricing";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import { usagePricing } from "@okouai/db/runtime/usage-pricing";
import { command } from "ccstate";
import { and, asc, eq, inArray } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import {
  settlementPricingCondition,
  settlementPricingKeys,
  USAGE_SETTLEMENT_BATCH_SIZE,
} from "./credit-usage-batch";

export const prepareUsageSettlementBatch$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly idempotencyKeys: readonly string[];
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    if (args.idempotencyKeys.length > USAGE_SETTLEMENT_BATCH_SIZE) {
      throw new Error("Usage settlement batch exceeds its event bound");
    }
    const events = await db
      .select({ event: usageEvent })
      .from(usageEvent)
      .where(
        and(
          eq(usageEvent.orgId, args.orgId),
          eq(usageEvent.status, "pending"),
          inArray(usageEvent.idempotencyKey, [...args.idempotencyKeys]),
        ),
      )
      .orderBy(asc(usageEvent.id))
      .limit(USAGE_SETTLEMENT_BATCH_SIZE);
    signal.throwIfAborted();
    const prices = await db
      .select()
      .from(usagePricing)
      .where(settlementPricingCondition(settlementPricingKeys(events)));
    signal.throwIfAborted();
    const records = events.map(({ event }) => {
      return event;
    });
    const priced = priceUsageEvents(records, prices, args.orgId, false);
    return { events, prices, records, priced };
  },
);
