import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { orgConcurrencySubscriptions } from "@okouai/db/schema/org-concurrency-subscription";
import { command, computed, type Computed } from "ccstate";
import { and, asc, eq, gt, inArray, sql, sum } from "drizzle-orm";
import { pgIntegerDecoder } from "../../lib/db-structured-result";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { db$, type ReadonlyDb } from "../external/db";

export const CONCURRENCY_SUBSCRIPTION_PURPOSE = "concurrency_subscription";
const CONCURRENCY_SUBSCRIPTION_ACTIVE_STATUSES = [
  "active",
  "trialing",
] as const;
export const CONCURRENCY_SUBSCRIPTION_PAYMENT_FAILED_STATUSES = [
  "past_due",
  "unpaid",
] as const;
const CONCURRENCY_PAYMENT_FAILURE_GRACE_MS = 24 * 60 * 60 * 1000;

export interface ActiveConcurrencySubscription {
  readonly id: string;
  readonly quantity: number;
  readonly currentPeriodEnd: Date | null;
  readonly cancelAtPeriodEnd: boolean;
  readonly scheduledQuantity: number | null;
  readonly scheduledChangeAt: Date | null;
}

export function activeConcurrencyPriceId(): string | undefined {
  return env("OKOU_PRICE_CONCURRENCY")?.[0];
}

export function isConcurrencyPriceId(priceId: string): boolean {
  return env("OKOU_PRICE_CONCURRENCY")?.includes(priceId) ?? false;
}

interface ConcurrencySubscriptionItemLike {
  readonly price: { readonly id: string };
  readonly quantity?: number | null;
  readonly current_period_end?: number | null;
}

export function findConcurrencySubscriptionItem<
  T extends ConcurrencySubscriptionItemLike,
>(items: readonly T[]): T | undefined {
  return items.find((item) => {
    return isConcurrencyPriceId(item.price.id);
  });
}

export function concurrencySubscriptionPeriodEnd(
  items: readonly ConcurrencySubscriptionItemLike[],
): Date | null {
  const periodEndUnix =
    findConcurrencySubscriptionItem(items)?.current_period_end;
  return typeof periodEndUnix === "number"
    ? new Date(periodEndUnix * 1000)
    : null;
}

export function concurrencySubscriptionSlots(
  items: readonly ConcurrencySubscriptionItemLike[],
): number | null {
  const quantity = findConcurrencySubscriptionItem(items)?.quantity;
  return typeof quantity === "number" && quantity > 0 ? quantity : null;
}

export function concurrencySubscriptionRowVersionWhere(args: {
  readonly stripeSubscriptionId: string;
  readonly updatedAtText: string;
  readonly rowVersion: string;
}) {
  return and(
    eq(
      orgConcurrencySubscriptions.stripeSubscriptionId,
      args.stripeSubscriptionId,
    ),
    eq(
      orgConcurrencySubscriptions.updatedAt,
      sql`${args.updatedAtText}::timestamp`,
    ),
    sql`${orgConcurrencySubscriptions}.xmin::text = ${args.rowVersion}`,
  );
}

/** Admission and the queue API must agree on which active runs use a slot. */
export function occupiesOrgSlot(orgId: string) {
  return and(
    eq(activeAgentRuns.orgId, orgId),
    eq(activeAgentRuns.countsTowardConcurrency, true),
  );
}

export function cappedBaseConcurrencyLimit(tierLimit: number): number {
  const cap = env("CONCURRENT_RUN_LIMIT_CAP");
  if (cap === 0) {
    return Number.POSITIVE_INFINITY;
  }
  if (tierLimit === 0) {
    return 0;
  }
  return cap === undefined ? tierLimit : Math.min(tierLimit, cap);
}

export function totalConcurrencyLimit(args: {
  readonly baseLimit: number;
  readonly paidSlots: number;
}): number {
  if (!Number.isFinite(args.baseLimit)) {
    return Number.POSITIVE_INFINITY;
  }
  return args.baseLimit + args.paidSlots;
}

function activePaidThroughCutoff(at: Date): Date {
  return new Date(at.getTime() - CONCURRENCY_PAYMENT_FAILURE_GRACE_MS);
}

const ACTIVE_CONCURRENCY_SUBSCRIPTION_COLUMNS = {
  id: orgConcurrencySubscriptions.stripeSubscriptionId,
  quantity: orgConcurrencySubscriptions.slots,
  currentPeriodEnd: orgConcurrencySubscriptions.currentPeriodEnd,
  cancelAtPeriodEnd: orgConcurrencySubscriptions.cancelAtPeriodEnd,
  scheduledQuantity: orgConcurrencySubscriptions.scheduledSlots,
  scheduledChangeAt: orgConcurrencySubscriptions.scheduledChangeAt,
} as const;

export function selectActiveConcurrencySubscriptions(
  db: ReadonlyDb,
  orgId: string,
  at: Date,
): Promise<ActiveConcurrencySubscription[]> {
  return db
    .select(ACTIVE_CONCURRENCY_SUBSCRIPTION_COLUMNS)
    .from(orgConcurrencySubscriptions)
    .where(activeConcurrencySubscriptionPredicate(orgId, at))
    .orderBy(
      asc(orgConcurrencySubscriptions.createdAt),
      asc(orgConcurrencySubscriptions.stripeSubscriptionId),
    );
}

export async function findActiveConcurrencySubscriptionRow(
  db: ReadonlyDb,
  orgId: string,
  subscriptionId: string,
  at: Date,
): Promise<ActiveConcurrencySubscription | null> {
  const [row] = await db
    .select(ACTIVE_CONCURRENCY_SUBSCRIPTION_COLUMNS)
    .from(orgConcurrencySubscriptions)
    .where(
      and(
        activeConcurrencySubscriptionPredicate(orgId, at),
        eq(orgConcurrencySubscriptions.stripeSubscriptionId, subscriptionId),
      ),
    )
    .limit(1);
  return row && row.quantity > 0 ? row : null;
}

export function activeConcurrencySubscriptionPredicate(
  orgId: string,
  at: Date,
) {
  return and(
    eq(orgConcurrencySubscriptions.orgId, orgId),
    inArray(orgConcurrencySubscriptions.subscriptionStatus, [
      ...CONCURRENCY_SUBSCRIPTION_ACTIVE_STATUSES,
      ...CONCURRENCY_SUBSCRIPTION_PAYMENT_FAILED_STATUSES,
    ]),
    gt(
      orgConcurrencySubscriptions.currentPeriodEnd,
      activePaidThroughCutoff(at),
    ),
  );
}

const PAID_CONCURRENCY_SLOT_SELECTION = {
  slots:
    sql`COALESCE(${sum(orgConcurrencySubscriptions.slots)}, 0)::int`.mapWith(
      pgIntegerDecoder,
    ),
} as const;

export function activePaidConcurrencySlots(
  orgId: string,
): Computed<Promise<number>> {
  return computed(async (get): Promise<number> => {
    const at = nowDate();
    const db = get(db$);
    const [row] = await db
      .select(PAID_CONCURRENCY_SLOT_SELECTION)
      .from(orgConcurrencySubscriptions)
      .where(activeConcurrencySubscriptionPredicate(orgId, at));
    return row?.slots ?? 0;
  });
}

export const loadActivePaidConcurrencySlots$ = command(
  async ({ get }, orgId: string, at: Date = nowDate()): Promise<number> => {
    const db = get(db$);
    const [row] = await db
      .select(PAID_CONCURRENCY_SLOT_SELECTION)
      .from(orgConcurrencySubscriptions)
      .where(activeConcurrencySubscriptionPredicate(orgId, at));
    return row?.slots ?? 0;
  },
);
