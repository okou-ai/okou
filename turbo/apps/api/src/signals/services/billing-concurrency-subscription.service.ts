import { randomUUID } from "node:crypto";

import { command } from "ccstate";

import { concurrencySubscriptionUpdatedAt } from "./concurrency-subscription-write";
import type {
  ConcurrencySubscriptionChangePreviewResponse,
  ConcurrencySubscriptionChangeResponse,
} from "@okouai/api-contracts/contracts/billing";
import { orgConcurrencySubscriptions } from "@okouai/db/schema/org-concurrency-subscription";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import {
  usagePackAllocationChanges,
  usagePackSubscriptionChanges,
} from "@okouai/db/schema/usage-pack-subscription";
import { and, eq } from "drizzle-orm";

import {
  getStripeClient,
  stripeErrorInfo,
  type StripeClient,
  type StripeInvoice,
  type StripeInvoiceCreatePreviewParams,
  type StripeInvoiceLine,
  type StripePriceRecurring,
  type StripeSchedulePhase,
  type StripeSchedulePhaseItemParam,
  type StripeSchedulePhaseParam,
  type StripeSubscription,
  type StripeSubscriptionItem,
  type StripeSubscriptionSchedule,
  type StripeSubscriptionUpdateItemParam,
} from "../external/stripe-client";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { settle } from "../utils";
import {
  activeConcurrencySubscriptionPredicate,
  type ActiveConcurrencySubscription,
  isConcurrencyPriceId,
} from "./org-concurrency-entitlements.service";
import { completeBillingOperationInvoice } from "./billing-operation-invoice.service";
import {
  setStripeSubscriptionPaymentMethod,
  type BillingPurchasePaymentMethod,
} from "./billing-payment-method.service";
import { subscriptionScheduleHasNoFutureChanges } from "./stripe-subscription-schedules.service";
import { stripAttributionMetadata } from "../../lib/attribution-metadata";
import {
  currentAndFutureSchedulePhases,
  expandedLatestInvoice,
  invoiceLineAmountWithTax as sharedInvoiceLineAmountWithTax,
  invoiceLinePriceId,
  discountSummary,
  discountExpansion,
  purchaseDiscounts,
  latestInvoiceId,
  listCompleteInvoiceLines,
  releaseTwoPhaseScheduleParams,
  scheduleEndBehavior,
  schedulePhaseItems as sharedSchedulePhaseItems,
  schedulePhaseParamWithItems,
  stripeObjectId,
  subscriptionPhaseItems,
  subscriptionPhaseItem,
} from "./stripe-billing-helpers";

const CONCURRENCY_SUBSCRIPTION_QUANTITY_MAX = 1000;

interface ConcurrencySubscriptionArgs {
  readonly orgId: string;
  readonly subscriptionId: string;
}

interface ConcurrencySubscriptionChangeArgs extends ConcurrencySubscriptionArgs {
  readonly quantity: number;
}

interface ConfirmedConcurrencySubscriptionChangeArgs extends ConcurrencySubscriptionChangeArgs {
  readonly paymentMethod?: BillingPurchasePaymentMethod;
}

interface StripeConcurrencySubscriptionChangeArgs extends ConcurrencySubscriptionArgs {
  readonly quantity: number;
  readonly mode: "absolute" | "increase" | "reduce";
  readonly hasScheduledConcurrencyChange: boolean;
  readonly paymentMethod?: BillingPurchasePaymentMethod;
}

export interface ConcurrencyQuote {
  readonly subscriptionId: string;
  readonly currentQuantity: number;
  readonly prorationTimestamp: number;
  readonly promotionId?: string;
}

function acceptsConcurrencyPromotion(
  subscription: StripeSubscription,
  item: StripeSubscriptionItem | undefined,
) {
  return (
    !subscription.schedule &&
    !subscription.cancel_at &&
    !subscription.cancel_at_period_end &&
    !subscription.discounts?.length &&
    !item?.discounts?.length
  );
}

interface AddStripeConcurrencySubscriptionItemArgs extends ConcurrencySubscriptionArgs {
  readonly quote?: ConcurrencyQuote;
  readonly priceId: string;
  readonly quantity: number;
  readonly paymentMethod?: BillingPurchasePaymentMethod;
}

type CancelConcurrencySubscriptionResult =
  | {
      readonly ok: true;
      readonly currentPeriodEnd: string | null;
    }
  | {
      readonly ok: false;
      readonly reason:
        "not_found" | "pending_update" | "plan_ending" | "billing_changed";
    };

type PreviewConcurrencySubscriptionChangeResult =
  | {
      readonly ok: true;
      readonly preview: ConcurrencySubscriptionChangePreviewResponse;
    }
  | {
      readonly ok: false;
      readonly reason:
        | "not_found"
        | "canceling"
        | "invalid_quantity"
        | "no_change"
        | "pending_update"
        | "plan_ending";
    };

type ChangeConcurrencySubscriptionResult =
  | {
      readonly ok: true;
      readonly response: ConcurrencySubscriptionChangeResponse;
    }
  | {
      readonly ok: false;
      readonly reason:
        | "billing_changed"
        | "not_found"
        | "canceling"
        | "invalid_quantity"
        | "pending_update"
        | "plan_ending";
    };

type StripeConcurrencySubscriptionChangeResult =
  | {
      readonly ok: true;
      readonly response: ConcurrencySubscriptionChangeResponse;
      readonly subscription: StripeSubscription;
    }
  | {
      readonly ok: false;
      readonly reason: "invalid_quantity" | "pending_update" | "plan_ending";
    };

const findActiveConcurrencySubscription$ = command(
  async (
    { set },
    args: ConcurrencySubscriptionArgs,
    signal: AbortSignal,
  ): Promise<ActiveConcurrencySubscription | null> => {
    const db = set(writeDb$);
    const [subscription] = await db
      .select({
        id: orgConcurrencySubscriptions.stripeSubscriptionId,
        quantity: orgConcurrencySubscriptions.slots,
        currentPeriodEnd: orgConcurrencySubscriptions.currentPeriodEnd,
        cancelAtPeriodEnd: orgConcurrencySubscriptions.cancelAtPeriodEnd,
        scheduledQuantity: orgConcurrencySubscriptions.scheduledSlots,
        scheduledChangeAt: orgConcurrencySubscriptions.scheduledChangeAt,
      })
      .from(orgConcurrencySubscriptions)
      .where(
        and(
          activeConcurrencySubscriptionPredicate(args.orgId, nowDate()),
          eq(
            orgConcurrencySubscriptions.stripeSubscriptionId,
            args.subscriptionId,
          ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return subscription && subscription.quantity > 0 ? subscription : null;
  },
);

function concurrencySubscriptionItem(
  items: readonly StripeSubscriptionItem[],
): {
  readonly id: string;
  readonly priceId: string;
  readonly quantity: number;
} | null {
  const item = concurrencyPriceItem(items);
  if (!item || !item.quantity) {
    return null;
  }
  return { id: item.id, priceId: item.price.id, quantity: item.quantity };
}

function requiredConcurrencySubscriptionItem(
  items: readonly StripeSubscriptionItem[],
): NonNullable<ReturnType<typeof concurrencySubscriptionItem>> {
  const item = concurrencySubscriptionItem(items);
  if (!item) {
    throw new Error("Concurrency subscription has no active concurrency item");
  }
  return item;
}

function subscriptionHasUnrelatedConcurrencyItems(
  subscription: StripeSubscription,
): boolean {
  return subscription.items.data.some((item) => {
    return !isConcurrencyPriceId(item.price.id);
  });
}

function concurrencyPriceItem(
  items: readonly StripeSubscriptionItem[],
): StripeSubscriptionItem | undefined {
  return items.find((candidate) => {
    return isConcurrencyPriceId(candidate.price.id);
  });
}

type ConcurrencyScheduleOwner = "plan" | "shared" | null;

function scheduleHasUnrelatedConcurrencyItems(
  schedule: StripeSubscriptionSchedule,
  planPriceId?: string,
): boolean {
  const currentStart = schedule.current_phase?.start_date;
  return (
    currentStart !== undefined &&
    schedule.phases.some((phase) => {
      return (
        phase.start_date >= currentStart &&
        (phase.items ?? []).some((item) => {
          const priceId = stripeObjectId(item.price);
          return (
            priceId !== null &&
            priceId !== planPriceId &&
            !isConcurrencyPriceId(priceId)
          );
        })
      );
    })
  );
}

const concurrencyScheduleOwner$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly subscriptionId: string;
      readonly schedule: StripeSubscriptionSchedule;
    },
    signal: AbortSignal,
  ): Promise<ConcurrencyScheduleOwner> => {
    const { orgId, subscriptionId, schedule } = args;
    const db = set(writeDb$);
    const [usagePackChange] = await db
      .select({
        subscriptionChangeId: usagePackAllocationChanges.subscriptionChangeId,
        sourceTier: usagePackSubscriptionChanges.sourceTier,
        targetTier: usagePackSubscriptionChanges.targetTier,
      })
      .from(usagePackAllocationChanges)
      .leftJoin(
        usagePackSubscriptionChanges,
        eq(
          usagePackSubscriptionChanges.id,
          usagePackAllocationChanges.subscriptionChangeId,
        ),
      )
      .where(
        and(
          eq(usagePackAllocationChanges.orgId, orgId),
          eq(usagePackAllocationChanges.stripeScheduleId, schedule.id),
          eq(usagePackAllocationChanges.status, "scheduled"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (usagePackChange) {
      return usagePackChange.subscriptionChangeId !== null &&
        usagePackChange.sourceTier !== usagePackChange.targetTier
        ? "plan"
        : "shared";
    }

    const [sharedSubscription] = await db
      .select({
        planPriceId: orgPlanEntitlements.stripePriceId,
        pendingPlanScheduleId: orgMetadata.pendingSubscriptionScheduleId,
      })
      .from(orgPlanEntitlements)
      .leftJoin(orgMetadata, eq(orgMetadata.orgId, orgPlanEntitlements.orgId))
      .where(
        and(
          eq(orgPlanEntitlements.orgId, orgId),
          eq(orgPlanEntitlements.stripeSubscriptionId, subscriptionId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!sharedSubscription?.planPriceId) {
      return scheduleHasUnrelatedConcurrencyItems(schedule) ? "shared" : null;
    }
    if (
      schedule.end_behavior !== "cancel" &&
      sharedSubscription.pendingPlanScheduleId !== schedule.id &&
      !scheduleHasUnrelatedConcurrencyItems(
        schedule,
        sharedSubscription.planPriceId,
      )
    ) {
      return null;
    }
    return schedulePreservesPlanItem(schedule, sharedSubscription.planPriceId)
      ? "shared"
      : "plan";
  },
);

function scheduleFinalEnd(schedule: StripeSubscriptionSchedule): number {
  const finalEnd = schedule.phases.reduce<number | null>((latest, phase) => {
    return latest === null || phase.end_date > latest ? phase.end_date : latest;
  }, schedule.current_phase?.end_date ?? null);
  if (finalEnd === null) {
    throw new Error("Stripe subscription schedule has no end date");
  }
  return finalEnd;
}

const planConcurrencyEnd$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly schedule: StripeSubscriptionSchedule;
    },
    signal: AbortSignal,
  ): Promise<number | null> => {
    const { orgId, schedule } = args;
    if (schedule.end_behavior === "cancel") {
      return scheduleFinalEnd(schedule);
    }

    const db = set(writeDb$);
    const [org] = await db
      .select({
        pendingScheduleId: orgMetadata.pendingSubscriptionScheduleId,
        pendingTargetTier: orgMetadata.pendingSubscriptionTargetTier,
        pendingChangeAt: orgMetadata.pendingSubscriptionChangeAt,
      })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, orgId))
      .limit(1);
    signal.throwIfAborted();
    if (
      org?.pendingScheduleId !== schedule.id ||
      (org.pendingTargetTier !== "pro" &&
        org.pendingTargetTier !== "limited-free-1") ||
      org.pendingChangeAt === null
    ) {
      return null;
    }
    return Math.floor(org.pendingChangeAt.getTime() / 1000);
  },
);

function schedulePreservesPlanItem(
  schedule: StripeSubscriptionSchedule,
  planPriceId: string,
): boolean {
  const phases = currentAndFutureSchedulePhases(schedule);
  const currentPhase = phases[0];
  if (!currentPhase) {
    throw new Error("Stripe subscription schedule lost its current phase");
  }
  const currentPlanItem = schedulePhaseItems(currentPhase).find((item) => {
    return item.price === planPriceId;
  });
  return (
    currentPlanItem !== undefined &&
    phases.every((phase) => {
      return schedulePhaseItems(phase).some((item) => {
        return (
          item.price === currentPlanItem.price &&
          item.quantity === currentPlanItem.quantity
        );
      });
    })
  );
}

function schedulePhaseItems(
  phase: StripeSchedulePhase,
): StripeSchedulePhaseItemParam[] {
  return sharedSchedulePhaseItems(phase, stripAttributionMetadata);
}

function schedulePhaseParams(
  phase: StripeSchedulePhase,
  args: {
    readonly items: StripeSchedulePhaseItemParam[];
    readonly period?: { readonly start: number; readonly end: number };
  },
): StripeSchedulePhaseParam {
  return schedulePhaseParamWithItems(phase, {
    startDate: args.period?.start ?? phase.start_date,
    endDate: args.period?.end ?? phase.end_date,
    items: args.items,
    allowOpenEnd: true,
    sanitizeMetadata: stripAttributionMetadata,
  });
}

function concurrencySchedulePhaseItems(
  phase: StripeSchedulePhase,
  priceId: string,
  targetQuantity: number,
): StripeSchedulePhaseItemParam[] {
  const items = schedulePhaseItems(phase);
  const existingConcurrencyItem = items.find((item) => {
    return isConcurrencyPriceId(item.price);
  });
  return [
    ...items.filter((item) => {
      return !isConcurrencyPriceId(item.price);
    }),
    ...(targetQuantity > 0
      ? [
          {
            ...existingConcurrencyItem,
            price: priceId,
            quantity: targetQuantity,
          },
        ]
      : []),
  ];
}

function concurrencyScheduleMergeParams(args: {
  readonly subscription: StripeSubscription;
  readonly schedule: StripeSubscriptionSchedule;
  readonly priceId: string;
  readonly targetQuantity: number;
  readonly prorationBehavior: "always_invoice" | "none";
}): NonNullable<StripeInvoiceCreatePreviewParams["schedule_details"]> {
  return {
    end_behavior: scheduleEndBehavior(args.schedule),
    proration_behavior: args.prorationBehavior,
    phases: currentAndFutureSchedulePhases(args.schedule).map((phase) => {
      return schedulePhaseParams(phase, {
        items: concurrencySchedulePhaseItems(
          phase,
          args.priceId,
          args.targetQuantity,
        ),
      });
    }),
  };
}

function planEndingConcurrencyScheduleMergeParams(args: {
  readonly subscription: StripeSubscription;
  readonly schedule: StripeSubscriptionSchedule;
  readonly priceId: string;
  readonly targetQuantity: number;
  readonly endsAt: number;
  readonly prorationBehavior: "always_invoice" | "none";
}): NonNullable<StripeInvoiceCreatePreviewParams["schedule_details"]> {
  const phases = currentAndFutureSchedulePhases(args.schedule);
  const firstPhase = phases[0];
  const finalPhase = phases[phases.length - 1];
  if (
    !firstPhase ||
    !finalPhase ||
    args.endsAt <= firstPhase.start_date ||
    args.endsAt > finalPhase.end_date
  ) {
    throw new Error("Stripe subscription schedule cannot be safely updated");
  }
  return {
    end_behavior: scheduleEndBehavior(args.schedule),
    proration_behavior: args.prorationBehavior,
    phases: phases.flatMap((phase) => {
      const activeItems = concurrencySchedulePhaseItems(
        phase,
        args.priceId,
        args.targetQuantity,
      );
      if (phase.end_date <= args.endsAt) {
        return [
          schedulePhaseParams(phase, {
            items: activeItems,
          }),
        ];
      }
      const endedItems = concurrencySchedulePhaseItems(phase, args.priceId, 0);
      if (phase.start_date >= args.endsAt) {
        return [
          schedulePhaseParams(phase, {
            items: endedItems,
          }),
        ];
      }
      return [
        schedulePhaseParams(phase, {
          items: activeItems,
          period: { start: phase.start_date, end: args.endsAt },
        }),
        schedulePhaseParams(phase, {
          items: endedItems,
          period: { start: args.endsAt, end: phase.end_date },
        }),
      ];
    }),
  };
}

function deferredConcurrencyScheduleMergeParams(args: {
  readonly subscription: StripeSubscription;
  readonly schedule: StripeSubscriptionSchedule;
  readonly priceId: string;
  readonly targetQuantity: number;
  readonly effectiveAt: number;
}): NonNullable<StripeInvoiceCreatePreviewParams["schedule_details"]> {
  const phases = currentAndFutureSchedulePhases(args.schedule);
  const firstPhase = phases[0];
  const finalPhase = phases[phases.length - 1];
  if (
    !firstPhase ||
    !finalPhase ||
    args.effectiveAt <= firstPhase.start_date ||
    args.effectiveAt >= finalPhase.end_date
  ) {
    throw new Error("Stripe subscription schedule cannot be safely updated");
  }
  return {
    end_behavior: scheduleEndBehavior(args.schedule),
    proration_behavior: "none",
    phases: phases.flatMap((phase) => {
      if (phase.end_date <= args.effectiveAt) {
        return [
          schedulePhaseParams(phase, {
            items: schedulePhaseItems(phase),
          }),
        ];
      }
      const updatedItems = concurrencySchedulePhaseItems(
        phase,
        args.priceId,
        args.targetQuantity,
      );
      if (phase.start_date >= args.effectiveAt) {
        return [
          schedulePhaseParams(phase, {
            items: updatedItems,
          }),
        ];
      }
      return [
        schedulePhaseParams(phase, {
          items: schedulePhaseItems(phase),
          period: {
            start: phase.start_date,
            end: args.effectiveAt,
          },
        }),
        schedulePhaseParams(phase, {
          items: updatedItems,
          period: {
            start: args.effectiveAt,
            end: phase.end_date,
          },
        }),
      ];
    }),
  };
}

function concurrencyItemPeriod(item: StripeSubscriptionItem): {
  readonly start: number;
  readonly end: number;
} {
  if (item.current_period_end <= item.current_period_start) {
    throw new Error("Concurrency subscription has an invalid billing period");
  }
  return {
    start: item.current_period_start,
    end: item.current_period_end,
  };
}

function concurrencySchedulePeriod(
  item: StripeSubscriptionItem,
  schedule: StripeSubscriptionSchedule | null,
): { readonly start: number; readonly end: number } {
  const itemPeriod = concurrencyItemPeriod(item);
  const start = schedule?.current_phase?.start_date ?? itemPeriod.start;
  if (itemPeriod.end <= start) {
    throw new Error("Concurrency schedule has an invalid current period");
  }
  return { start, end: itemPeriod.end };
}

function concurrencyRecurringDuration(
  item: StripeSubscriptionItem,
): StripePriceRecurring {
  const recurring = item.price.recurring;
  if (!recurring) {
    throw new Error("Concurrency subscription price is not recurring");
  }
  return {
    interval: recurring.interval,
    interval_count: recurring.interval_count,
  };
}

function scheduleFutureItems(
  subscription: StripeSubscription,
  schedule: StripeSubscriptionSchedule | null,
  targetQuantity: number,
): StripeSchedulePhaseItemParam[] {
  const phase = schedule?.phases.at(-1);
  const baseItems = phase?.items?.length
    ? schedulePhaseItems(phase)
    : subscriptionPhaseItems(subscription);
  const currentItem = concurrencyPriceItem(subscription.items.data);
  if (!currentItem) {
    throw new Error("Concurrency subscription has no active concurrency item");
  }
  return [
    ...baseItems.filter((item) => {
      return !isConcurrencyPriceId(item.price);
    }),
    ...(targetQuantity > 0
      ? [{ ...subscriptionPhaseItem(currentItem), quantity: targetQuantity }]
      : []),
  ];
}

function concurrencyScheduleUpdateParams(
  subscription: StripeSubscription,
  schedule: StripeSubscriptionSchedule | null,
  targetQuantity: number,
  period: { readonly start: number; readonly end: number },
): NonNullable<StripeInvoiceCreatePreviewParams["schedule_details"]> {
  const item = concurrencyPriceItem(subscription.items.data);
  if (!item?.quantity) {
    throw new Error("Concurrency subscription has no active concurrency item");
  }
  return releaseTwoPhaseScheduleParams({
    subscription,
    period,
    nextDuration: concurrencyRecurringDuration(item),
    nextItems: scheduleFutureItems(subscription, schedule, targetQuantity),
  });
}

async function scheduleConcurrencyChange(
  subscription: StripeSubscription,
  targetQuantity: number,
  signal: AbortSignal,
): Promise<Date> {
  const item = concurrencyPriceItem(subscription.items.data);
  if (!item?.quantity) {
    throw new Error("Concurrency subscription has no active concurrency item");
  }
  const stripe = getStripeClient();
  const existingScheduleId = stripeObjectId(subscription.schedule);
  const existingSchedule = existingScheduleId
    ? await stripe.subscriptionSchedules.retrieve(existingScheduleId)
    : null;
  signal.throwIfAborted();
  const createdSchedule = existingScheduleId
    ? null
    : await stripe.subscriptionSchedules.create(
        { from_subscription: subscription.id },
        {
          idempotencyKey: `concurrency-change:${subscription.id}:${randomUUID()}:schedule-create`,
        },
      );
  signal.throwIfAborted();
  const schedule = existingSchedule ?? createdSchedule;
  const scheduleId = existingScheduleId ?? schedule?.id;
  if (!scheduleId) {
    throw new Error("Stripe did not return a subscription schedule ID");
  }
  const schedulePeriod = concurrencySchedulePeriod(item, schedule);
  await stripe.subscriptionSchedules.update(
    scheduleId,
    concurrencyScheduleUpdateParams(
      subscription,
      existingSchedule,
      targetQuantity,
      schedulePeriod,
    ),
    {
      idempotencyKey: `concurrency-change:${subscription.id}:${randomUUID()}:schedule-update`,
    },
  );
  signal.throwIfAborted();
  return new Date(schedulePeriod.end * 1000);
}

async function appliedConcurrencyChangeResponse(
  stripe: StripeClient,
  subscription: StripeSubscription,
  targetQuantity: number,
  signal: AbortSignal,
): Promise<ConcurrencySubscriptionChangeResponse> {
  const invoice = expandedLatestInvoice(subscription);
  if (!invoice) {
    return { status: "processing", hostedInvoiceUrl: null };
  }
  const result = await completeBillingOperationInvoice(
    stripe,
    invoice,
    `concurrency:${subscription.id}:${targetQuantity}`,
    signal,
  );
  if (result.status === "pending_payment") {
    return result;
  }
  return { status: "processing", hostedInvoiceUrl: null };
}

function isConcurrencyPaymentActionRequired(error: unknown): boolean {
  const code = stripeErrorInfo(error)?.code;
  return (
    code === "authentication_required" ||
    code === "invoice_payment_intent_requires_action" ||
    code === "payment_intent_action_required"
  );
}

async function appliedScheduledConcurrencyChangeResponse(
  stripe: StripeClient,
  subscription: StripeSubscription,
  previousInvoiceId: string | null,
  settleInvoice: boolean,
  signal: AbortSignal,
): Promise<ConcurrencySubscriptionChangeResponse> {
  let invoice = expandedLatestInvoice(subscription);
  let paymentError: unknown;
  if (
    !invoice ||
    invoice.id === previousInvoiceId ||
    invoice.paid === true ||
    invoice.status === "paid"
  ) {
    return { status: "processing", hostedInvoiceUrl: null };
  }
  if (!settleInvoice) {
    return { status: "processing", hostedInvoiceUrl: null };
  }

  const idempotencyKeyPrefix = `concurrency-change:${subscription.id}:${invoice.id}`;
  if (invoice.status === "draft") {
    invoice = await stripe.invoices.finalizeInvoice(
      invoice.id,
      {},
      { idempotencyKey: `${idempotencyKeyPrefix}:finalize` },
    );
    signal.throwIfAborted();
  }
  if (invoice.status === "open") {
    const paid = await settle(
      stripe.invoices.pay(
        invoice.id,
        {},
        { idempotencyKey: `${idempotencyKeyPrefix}:pay` },
      ),
      signal,
    );
    if (paid.ok) {
      invoice = paid.value;
    } else {
      paymentError = paid.error;
      invoice = await stripe.invoices.retrieve(invoice.id);
      signal.throwIfAborted();
    }
  }
  if (invoice.paid === true || invoice.status === "paid") {
    return { status: "completed", hostedInvoiceUrl: null };
  }
  if (!invoice.hosted_invoice_url) {
    if (paymentError && !isConcurrencyPaymentActionRequired(paymentError)) {
      throw paymentError;
    }
    throw new Error("Stripe concurrency invoice could not be paid");
  }
  return {
    status: "pending_payment",
    hostedInvoiceUrl: invoice.hosted_invoice_url,
  };
}

async function applyConcurrencyToAttachedSchedule(
  stripe: StripeClient,
  args: {
    readonly subscription: StripeSubscription;
    readonly scheduleId: string;
    readonly schedule: StripeSubscriptionSchedule;
    readonly priceId: string;
    readonly targetQuantity: number;
    readonly prorationBehavior: "always_invoice" | "none";
    readonly planEndsAt?: number;
  },
  signal: AbortSignal,
): Promise<{
  readonly response: ConcurrencySubscriptionChangeResponse;
  readonly subscription: StripeSubscription;
}> {
  const previousInvoiceId = latestInvoiceId(args.subscription);
  await stripe.subscriptionSchedules.update(
    args.scheduleId,
    args.planEndsAt === undefined
      ? concurrencyScheduleMergeParams({
          subscription: args.subscription,
          schedule: args.schedule,
          priceId: args.priceId,
          targetQuantity: args.targetQuantity,
          prorationBehavior: args.prorationBehavior,
        })
      : planEndingConcurrencyScheduleMergeParams({
          subscription: args.subscription,
          schedule: args.schedule,
          priceId: args.priceId,
          targetQuantity: args.targetQuantity,
          endsAt: args.planEndsAt,
          prorationBehavior: args.prorationBehavior,
        }),
    {
      idempotencyKey: `concurrency-change:${args.subscription.id}:${randomUUID()}:schedule-update`,
    },
  );
  signal.throwIfAborted();
  const updatedSubscription = await stripe.subscriptions.retrieve(
    args.subscription.id,
    { expand: ["latest_invoice"] },
  );
  signal.throwIfAborted();
  return {
    response: await appliedScheduledConcurrencyChangeResponse(
      stripe,
      updatedSubscription,
      previousInvoiceId,
      args.prorationBehavior === "always_invoice",
      signal,
    ),
    subscription: updatedSubscription,
  };
}

async function scheduleConcurrencyOnSharedSchedule(
  stripe: StripeClient,
  args: {
    readonly subscription: StripeSubscription;
    readonly scheduleId: string;
    readonly schedule: StripeSubscriptionSchedule;
    readonly priceId: string;
    readonly targetQuantity: number;
  },
  signal: AbortSignal,
): Promise<Date> {
  const item = concurrencyPriceItem(args.subscription.items.data);
  if (!item?.quantity) {
    throw new Error("Concurrency subscription has no active concurrency item");
  }
  const effectiveAt = concurrencyItemPeriod(item).end;
  await stripe.subscriptionSchedules.update(
    args.scheduleId,
    deferredConcurrencyScheduleMergeParams({
      subscription: args.subscription,
      schedule: args.schedule,
      priceId: args.priceId,
      targetQuantity: args.targetQuantity,
      effectiveAt,
    }),
    {
      idempotencyKey: `concurrency-change:${args.subscription.id}:${randomUUID()}:schedule-update`,
    },
  );
  signal.throwIfAborted();
  return new Date(effectiveAt * 1000);
}

function matchesConcurrencyQuote(
  subscription: StripeSubscription,
  item: StripeSubscriptionItem | undefined,
  quote: ConcurrencyQuote | undefined,
) {
  return (
    !quote ||
    (subscription.id === quote.subscriptionId &&
      (item?.quantity ?? 0) === quote.currentQuantity &&
      (!quote.promotionId || acceptsConcurrencyPromotion(subscription, item)))
  );
}

// Preview and update must use the same item, promotion scope and proration date.
function concurrencyPurchaseDetails(
  item: StripeSubscriptionItem | undefined,
  priceId: string | undefined,
  quantity: number,
  quote: ConcurrencyQuote | undefined,
) {
  return {
    items: [
      {
        ...(item ? { id: item.id } : { price: priceId }),
        quantity,
        ...purchaseDiscounts(quote?.promotionId),
      },
    ],
    proration_date:
      quote?.prorationTimestamp ?? Math.floor(nowDate().getTime() / 1000),
  };
}

export const addStripeConcurrencySubscriptionItem$ = command(
  async (
    { set },
    args: AddStripeConcurrencySubscriptionItemArgs,
    signal: AbortSignal,
  ): Promise<StripeConcurrencySubscriptionChangeResult> => {
    if (
      !Number.isSafeInteger(args.quantity) ||
      args.quantity < 1 ||
      args.quantity > CONCURRENCY_SUBSCRIPTION_QUANTITY_MAX
    ) {
      return { ok: false, reason: "invalid_quantity" };
    }

    const stripe = getStripeClient();
    const subscription = await stripe.subscriptions.retrieve(
      args.subscriptionId,
      { expand: ["latest_invoice"] },
    );
    signal.throwIfAborted();

    if (subscription.pending_update) {
      const pendingItem = concurrencyPriceItem(
        subscription.pending_update.subscription_items ?? [],
      );
      return pendingItem?.quantity === args.quantity
        ? {
            ok: true,
            response: await appliedConcurrencyChangeResponse(
              stripe,
              subscription,
              args.quantity,
              signal,
            ),
            subscription,
          }
        : { ok: false, reason: "pending_update" };
    }

    const currentItem = concurrencyPriceItem(subscription.items.data);
    if (!matchesConcurrencyQuote(subscription, currentItem, args.quote)) {
      return { ok: false, reason: "pending_update" };
    }
    if (currentItem?.quantity === args.quantity) {
      return {
        ok: true,
        response: { status: "completed", hostedInvoiceUrl: null },
        subscription,
      };
    }
    const schedulePreparation = await set(
      prepareConcurrencySchedule$,
      {
        orgId: args.orgId,
        subscription,
        hasScheduledConcurrencyChange: false,
      },
      signal,
    );
    if (!schedulePreparation.ok) {
      return { ok: false, reason: "pending_update" };
    }
    if (
      schedulePreparation.kind === "plan" ||
      schedulePreparation.kind === "shared"
    ) {
      const applied = await applyConcurrencyToAttachedSchedule(
        stripe,
        {
          subscription,
          scheduleId: schedulePreparation.id,
          schedule: schedulePreparation.schedule,
          priceId: currentItem?.price.id ?? args.priceId,
          targetQuantity: args.quantity,
          prorationBehavior: "always_invoice",
          ...(schedulePreparation.kind === "plan"
            ? { planEndsAt: schedulePreparation.endsAt }
            : {}),
        },
        signal,
      );
      return {
        ok: true,
        response: applied.response,
        subscription: applied.subscription,
      };
    }
    if (schedulePreparation.kind === "neutral") {
      await stripe.subscriptionSchedules.release(schedulePreparation.id, {
        preserve_cancel_date: true,
      });
      signal.throwIfAborted();
    }

    if (args.paymentMethod) {
      await setStripeSubscriptionPaymentMethod(
        stripe,
        subscription.id,
        args.paymentMethod,
        signal,
      );
    }

    const updatedSubscription = await stripe.subscriptions.update(
      subscription.id,
      {
        ...concurrencyPurchaseDetails(
          currentItem,
          args.priceId,
          args.quantity,
          args.quote,
        ),
        payment_behavior: "pending_if_incomplete",
        proration_behavior: "always_invoice",
        expand: ["latest_invoice"],
      },
    );
    signal.throwIfAborted();
    return {
      ok: true,
      response: await appliedConcurrencyChangeResponse(
        stripe,
        updatedSubscription,
        args.quantity,
        signal,
      ),
      subscription: updatedSubscription,
    };
  },
);

function invoiceLineAmountWithTax(line: StripeInvoiceLine): number {
  return sharedInvoiceLineAmountWithTax(line, {
    subtractDiscounts: true,
    errorMessage: "Stripe concurrency preview line has an invalid amount",
  });
}

function concurrencyLinesOnly(lines: readonly StripeInvoiceLine[]) {
  return lines.filter((line) => {
    const priceId = invoiceLinePriceId(line);
    return priceId !== null && isConcurrencyPriceId(priceId);
  });
}

function recurringConcurrencyAmount(
  invoice: StripeInvoice,
  lines: readonly StripeInvoiceLine[],
  allowNoConcurrencyLines = false,
): number {
  const concurrencyLines = concurrencyLinesOnly(lines);
  const amount = concurrencyLines.reduce((total, line) => {
    return total + invoiceLineAmountWithTax(line);
  }, 0);
  if (
    invoice.currency.length !== 3 ||
    (!allowNoConcurrencyLines && concurrencyLines.length === 0) ||
    !Number.isSafeInteger(amount) ||
    amount < 0
  ) {
    throw new Error(
      "Stripe concurrency recurring preview has an invalid amount",
    );
  }
  return amount;
}

function preparedScheduleEndsConcurrency(
  schedule: AvailableConcurrencySchedule,
): boolean {
  if (schedule.kind === "plan") {
    return true;
  }
  return (
    (schedule.kind === "concurrency" || schedule.kind === "shared") &&
    schedule.schedule.end_behavior === "cancel"
  );
}

function immediateProrationAmount(
  lines: readonly StripeInvoiceLine[],
  prorationTimestamp: number,
): number {
  const prorationLines = lines.filter((line) => {
    const priceId = invoiceLinePriceId(line);
    return (
      line.parent?.subscription_item_details?.proration === true &&
      line.period.start === prorationTimestamp &&
      priceId !== null &&
      isConcurrencyPriceId(priceId)
    );
  });
  const amount = prorationLines.reduce((total, line) => {
    return total + invoiceLineAmountWithTax(line);
  }, 0);
  if (prorationLines.length === 0 || !Number.isSafeInteger(amount)) {
    throw new Error("Stripe concurrency preview has an invalid amount");
  }
  return Math.max(0, amount);
}

async function concurrencyPreviewLines(
  stripe: StripeClient,
  immediatePreview: StripeInvoice,
  recurringPreview: StripeInvoice,
  signal: AbortSignal,
): Promise<
  readonly [readonly StripeInvoiceLine[], readonly StripeInvoiceLine[]]
> {
  if (immediatePreview.currency !== recurringPreview.currency) {
    throw new Error(
      "Stripe concurrency previews returned different currencies",
    );
  }
  const lines = await Promise.all([
    listCompleteInvoiceLines(stripe, immediatePreview, signal),
    listCompleteInvoiceLines(stripe, recurringPreview, signal),
  ]);
  signal.throwIfAborted();
  return lines;
}

interface StripeConcurrencySubscriptionPreviewArgs extends ConcurrencySubscriptionArgs {
  readonly quote?: ConcurrencyQuote;
  readonly priceId?: string;
  readonly quantity: number;
  readonly mode: "absolute" | "increase";
  readonly hasScheduledConcurrencyChange: boolean;
}

function previewTargetQuantity(
  currentQuantity: number,
  args: StripeConcurrencySubscriptionPreviewArgs,
): number {
  return args.mode === "increase"
    ? currentQuantity + args.quantity
    : args.quantity;
}

function concurrencyPreviewPriceId(
  item: StripeSubscriptionItem | undefined,
  args: StripeConcurrencySubscriptionPreviewArgs,
): string {
  const priceId = item?.price.id ?? args.priceId;
  if (!priceId) {
    throw new Error("Concurrency subscription has no active concurrency item");
  }
  return priceId;
}

interface DeferredConcurrencyPreviewArgs {
  readonly item: StripeSubscriptionItem;
  readonly currentQuantity: number;
  readonly targetQuantity: number;
  readonly recurringPreview: StripeInvoice;
  readonly recurringLines: readonly StripeInvoiceLine[];
}

function deferredConcurrencyPreviewResponse(
  args: DeferredConcurrencyPreviewArgs,
): PreviewConcurrencySubscriptionChangeResult {
  return {
    ok: true,
    preview: {
      currentQuantity: args.currentQuantity,
      targetQuantity: args.targetQuantity,
      immediateAmountCents: 0,
      ...discountSummary(
        args.recurringPreview,
        concurrencyLinesOnly(args.recurringLines),
      ),
      nextRecurringAmountCents: recurringConcurrencyAmount(
        args.recurringPreview,
        args.recurringLines,
      ),
      currency: args.recurringPreview.currency,
      ...(args.targetQuantity < args.currentQuantity
        ? {
            effectiveAt: new Date(
              concurrencyItemPeriod(args.item).end * 1000,
            ).toISOString(),
          }
        : {}),
    },
  };
}

interface ScheduledConcurrencyPreview {
  readonly id: string;
  readonly item: StripeSubscriptionItem | null;
  readonly kind: "concurrency" | "neutral" | "plan" | "shared";
  readonly priceId: string;
  readonly schedule: StripeSubscriptionSchedule;
  readonly planEndsAt?: number;
}

function scheduledConcurrencyPreview(
  schedule: AvailableConcurrencySchedule,
  item: StripeSubscriptionItem | undefined,
  priceId: string,
): ScheduledConcurrencyPreview | null {
  switch (schedule.kind) {
    case "concurrency":
    case "neutral":
    case "shared": {
      return {
        id: schedule.id,
        item: item ?? null,
        kind: schedule.kind,
        priceId,
        schedule: schedule.schedule,
      };
    }
    case "plan": {
      return {
        id: schedule.id,
        item: item ?? null,
        kind: schedule.kind,
        priceId,
        schedule: schedule.schedule,
        planEndsAt: schedule.endsAt,
      };
    }
    case "none": {
      return null;
    }
  }
}

function concurrencyRecurringPreviewParams(
  subscription: StripeSubscription,
  items: StripeSubscriptionUpdateItemParam[],
  currentQuantity: number,
  targetQuantity: number,
  scheduledPreview: ScheduledConcurrencyPreview | null,
): StripeInvoiceCreatePreviewParams {
  if (!scheduledPreview) {
    return {
      subscription: subscription.id,
      ...(subscription.discounts?.length ||
      subscription.items.data.some((item) => {
        return !!item.discounts?.length;
      })
        ? discountExpansion()
        : {}),
      preview_mode: "recurring",
      subscription_details: { items, proration_behavior: "none" },
    };
  }
  if (
    scheduledPreview.kind === "shared" ||
    (scheduledPreview.kind === "neutral" && scheduledPreview.item === null)
  ) {
    if (targetQuantity >= currentQuantity) {
      return {
        schedule: scheduledPreview.id,
        preview_mode: "next",
        schedule_details: concurrencyScheduleMergeParams({
          subscription,
          schedule: scheduledPreview.schedule,
          priceId: scheduledPreview.priceId,
          targetQuantity,
          prorationBehavior: "none",
        }),
      };
    }
    if (!scheduledPreview.item) {
      throw new Error("Concurrency schedule has no active concurrency item");
    }
    return {
      schedule: scheduledPreview.id,
      preview_mode: "next",
      schedule_details: deferredConcurrencyScheduleMergeParams({
        subscription,
        schedule: scheduledPreview.schedule,
        priceId: scheduledPreview.priceId,
        targetQuantity,
        effectiveAt: concurrencyItemPeriod(scheduledPreview.item).end,
      }),
    };
  }
  if (scheduledPreview.kind === "plan") {
    if (scheduledPreview.planEndsAt === undefined) {
      throw new Error("Plan schedule has no concurrency end date");
    }
    return {
      schedule: scheduledPreview.id,
      preview_mode: "next",
      schedule_details: planEndingConcurrencyScheduleMergeParams({
        subscription,
        schedule: scheduledPreview.schedule,
        priceId: scheduledPreview.priceId,
        targetQuantity,
        endsAt: scheduledPreview.planEndsAt,
        prorationBehavior: "none",
      }),
    };
  }
  if (!scheduledPreview.item) {
    throw new Error("Concurrency schedule has no active concurrency item");
  }
  return {
    schedule: scheduledPreview.id,
    preview_mode: "next",
    schedule_details: concurrencyScheduleUpdateParams(
      subscription,
      targetQuantity < currentQuantity ? scheduledPreview.schedule : null,
      targetQuantity,
      concurrencySchedulePeriod(
        scheduledPreview.item,
        scheduledPreview.schedule,
      ),
    ),
  };
}

type PreparedConcurrencySchedule =
  | { readonly ok: true; readonly kind: "none" }
  | {
      readonly ok: true;
      readonly kind: "neutral";
      readonly id: string;
      readonly schedule: StripeSubscriptionSchedule;
    }
  | {
      readonly ok: true;
      readonly kind: "concurrency";
      readonly id: string;
      readonly schedule: StripeSubscriptionSchedule;
    }
  | {
      readonly ok: true;
      readonly kind: "shared";
      readonly id: string;
      readonly schedule: StripeSubscriptionSchedule;
    }
  | {
      readonly ok: true;
      readonly kind: "plan";
      readonly id: string;
      readonly schedule: StripeSubscriptionSchedule;
      readonly endsAt: number;
    }
  | { readonly ok: false };

type AvailableConcurrencySchedule = Exclude<
  PreparedConcurrencySchedule,
  { readonly ok: false }
>;

function concurrencySubscriptionCancellationEnd(
  subscription: StripeSubscription,
  billingPeriodItem: StripeSubscriptionItem,
  schedule: AvailableConcurrencySchedule,
): number | null {
  if (
    (schedule.kind === "concurrency" ||
      schedule.kind === "plan" ||
      schedule.kind === "shared") &&
    schedule.schedule.end_behavior === "cancel"
  ) {
    return scheduleFinalEnd(schedule.schedule);
  }
  if (schedule.kind === "plan") {
    return schedule.endsAt;
  }
  if (subscription.cancel_at !== null && subscription.cancel_at !== undefined) {
    return subscription.cancel_at;
  }
  return subscription.cancel_at_period_end
    ? concurrencyItemPeriod(billingPeriodItem).end
    : null;
}

function planEndsBeforeDeferredConcurrencyChange(
  subscription: StripeSubscription,
  item: StripeSubscriptionItem,
  schedule: AvailableConcurrencySchedule,
): boolean {
  if (schedule.kind === "plan") {
    return true;
  }
  const cancellationEnd = concurrencySubscriptionCancellationEnd(
    subscription,
    item,
    schedule,
  );
  return (
    cancellationEnd !== null &&
    cancellationEnd <= concurrencyItemPeriod(item).end
  );
}

const prepareConcurrencySchedule$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly subscription: StripeSubscription;
      readonly hasScheduledConcurrencyChange: boolean;
    },
    signal: AbortSignal,
  ): Promise<PreparedConcurrencySchedule> => {
    const stripe = getStripeClient();
    const scheduleId = stripeObjectId(args.subscription.schedule);
    if (!scheduleId) {
      return { ok: true, kind: "none" };
    }
    const schedule = await stripe.subscriptionSchedules.retrieve(scheduleId);
    signal.throwIfAborted();
    const owner = await set(
      concurrencyScheduleOwner$,
      {
        orgId: args.orgId,
        subscriptionId: args.subscription.id,
        schedule,
      },
      signal,
    );
    signal.throwIfAborted();
    if (owner === "plan") {
      const endsAt = await set(
        planConcurrencyEnd$,
        { orgId: args.orgId, schedule },
        signal,
      );
      signal.throwIfAborted();
      return endsAt === null
        ? { ok: false }
        : { ok: true, kind: "plan", id: scheduleId, schedule, endsAt };
    }
    if (owner === "shared") {
      return { ok: true, kind: "shared", id: scheduleId, schedule };
    }
    if (args.hasScheduledConcurrencyChange) {
      return { ok: true, kind: "concurrency", id: scheduleId, schedule };
    }
    return subscriptionScheduleHasNoFutureChanges(args.subscription, schedule)
      ? { ok: true, kind: "neutral", id: scheduleId, schedule }
      : { ok: false };
  },
);

async function schedulePreparedConcurrencyReduction(
  args: {
    readonly stripe: StripeClient;
    readonly subscription: StripeSubscription;
    readonly schedule: AvailableConcurrencySchedule;
    readonly item: NonNullable<ReturnType<typeof concurrencySubscriptionItem>>;
    readonly targetQuantity: number;
  },
  signal: AbortSignal,
): Promise<Date> {
  return args.schedule.kind === "shared"
    ? await scheduleConcurrencyOnSharedSchedule(
        args.stripe,
        {
          subscription: args.subscription,
          scheduleId: args.schedule.id,
          schedule: args.schedule.schedule,
          priceId: args.item.priceId,
          targetQuantity: args.targetQuantity,
        },
        signal,
      )
    : await scheduleConcurrencyChange(
        args.subscription,
        args.targetQuantity,
        signal,
      );
}

async function previewConcurrencyIncrease(
  stripe: StripeClient,
  args: {
    readonly subscription: StripeSubscription;
    readonly items: StripeSubscriptionUpdateItemParam[];
    readonly currentQuantity: number;
    readonly targetQuantity: number;
    readonly recurringPreviewParams: StripeInvoiceCreatePreviewParams;
    readonly schedulePreparation: AvailableConcurrencySchedule;
    readonly prorationTimestamp: number;
  },
  signal: AbortSignal,
): Promise<PreviewConcurrencySubscriptionChangeResult> {
  const subscriptionWillEnd =
    args.subscription.cancel_at_period_end ||
    (args.subscription.cancel_at !== null &&
      args.subscription.cancel_at !== undefined);
  const [immediatePreview, recurringPreviewResult] = await Promise.all([
    stripe.invoices.createPreview({
      subscription: args.subscription.id,
      preview_mode: "next",
      subscription_details: {
        ...(args.subscription.cancel_at_period_end
          ? { cancel_at_period_end: false }
          : args.subscription.cancel_at !== null &&
              args.subscription.cancel_at !== undefined
            ? { cancel_at: "" as const }
            : {}),
        items: args.items,
        proration_behavior: "always_invoice",
        proration_date: args.prorationTimestamp,
      },
    }),
    subscriptionWillEnd
      ? null
      : settle(
          stripe.invoices.createPreview(args.recurringPreviewParams),
          signal,
        ),
  ]);
  signal.throwIfAborted();
  let recurringPreview: StripeInvoice | null;
  if (recurringPreviewResult === null) {
    recurringPreview = null;
  } else if (!recurringPreviewResult.ok) {
    const cancellationSchedule =
      (args.schedulePreparation.kind === "concurrency" ||
        args.schedulePreparation.kind === "plan" ||
        args.schedulePreparation.kind === "shared") &&
      args.schedulePreparation.schedule.end_behavior === "cancel";
    if (
      stripeErrorInfo(recurringPreviewResult.error)?.code !==
        "invoice_upcoming_none" ||
      !cancellationSchedule
    ) {
      throw recurringPreviewResult.error;
    }
    recurringPreview = null;
  } else {
    recurringPreview = recurringPreviewResult.value;
  }
  if (!recurringPreview) {
    const immediateLines = await listCompleteInvoiceLines(
      stripe,
      immediatePreview,
      signal,
    );
    return {
      ok: true,
      preview: {
        currentQuantity: args.currentQuantity,
        targetQuantity: args.targetQuantity,
        immediateAmountCents: immediateProrationAmount(
          immediateLines,
          args.prorationTimestamp,
        ),
        nextRecurringAmountCents: 0,
        currency: immediatePreview.currency,
      },
    };
  }

  const [immediateLines, recurringLines] = await concurrencyPreviewLines(
    stripe,
    immediatePreview,
    recurringPreview,
    signal,
  );
  return {
    ok: true,
    preview: {
      currentQuantity: args.currentQuantity,
      targetQuantity: args.targetQuantity,
      immediateAmountCents: immediateProrationAmount(
        immediateLines,
        args.prorationTimestamp,
      ),
      ...discountSummary(
        recurringPreview,
        concurrencyLinesOnly(recurringLines),
      ),
      nextRecurringAmountCents: recurringConcurrencyAmount(
        recurringPreview,
        recurringLines,
        preparedScheduleEndsConcurrency(args.schedulePreparation),
      ),
      currency: recurringPreview.currency,
    },
  };
}

function withPromotionAvailability(
  increase: PreviewConcurrencySubscriptionChangeResult,
  subscription: StripeSubscription,
  item: StripeSubscriptionItem | undefined,
  quote: ConcurrencyQuote | undefined,
): PreviewConcurrencySubscriptionChangeResult {
  if (
    quote &&
    increase.ok &&
    acceptsConcurrencyPromotion(subscription, item) &&
    (!increase.preview.appliedDiscounts?.length || quote.promotionId)
  ) {
    return {
      ok: true,
      preview: { ...increase.preview, promotionCodesEnabled: true },
    };
  }
  return increase;
}
export const previewStripeConcurrencySubscriptionChange$ = command(
  async (
    { set },
    args: StripeConcurrencySubscriptionPreviewArgs,
    signal: AbortSignal,
  ): Promise<PreviewConcurrencySubscriptionChangeResult> => {
    const stripe = getStripeClient();
    const subscription = await stripe.subscriptions.retrieve(
      args.subscriptionId,
    );
    signal.throwIfAborted();
    const item = concurrencyPriceItem(subscription.items.data);
    const concurrencyPriceId = concurrencyPreviewPriceId(item, args);
    if (subscription.pending_update) {
      return { ok: false, reason: "pending_update" };
    }
    const currentQuantity = item?.quantity ?? 0;
    if (!matchesConcurrencyQuote(subscription, item, args.quote)) {
      return { ok: false, reason: "pending_update" };
    }
    const targetQuantity = previewTargetQuantity(currentQuantity, args);
    if (
      !Number.isSafeInteger(targetQuantity) ||
      targetQuantity < 1 ||
      targetQuantity > CONCURRENCY_SUBSCRIPTION_QUANTITY_MAX
    ) {
      return { ok: false, reason: "invalid_quantity" };
    }
    const schedulePreparation = await set(
      prepareConcurrencySchedule$,
      {
        orgId: args.orgId,
        subscription,
        hasScheduledConcurrencyChange: args.hasScheduledConcurrencyChange,
      },
      signal,
    );
    if (!schedulePreparation.ok) {
      return { ok: false, reason: "pending_update" };
    }
    if (
      targetQuantity === currentQuantity &&
      !args.hasScheduledConcurrencyChange
    ) {
      return { ok: false, reason: "no_change" };
    }

    const { proration_date: prorationTimestamp, items } =
      concurrencyPurchaseDetails(
        item,
        args.priceId,
        targetQuantity,
        args.quote,
      );
    const scheduledPreview = scheduledConcurrencyPreview(
      schedulePreparation,
      item,
      concurrencyPriceId,
    );
    if (
      item &&
      targetQuantity < currentQuantity &&
      planEndsBeforeDeferredConcurrencyChange(
        subscription,
        item,
        schedulePreparation,
      )
    ) {
      return { ok: false, reason: "plan_ending" };
    }
    const recurringPreviewParams = concurrencyRecurringPreviewParams(
      subscription,
      items,
      currentQuantity,
      targetQuantity,
      scheduledPreview,
    );
    const deferred = targetQuantity <= currentQuantity;
    if (deferred) {
      if (!item) {
        throw new Error(
          "Deferred concurrency change has no active concurrency item",
        );
      }
      const recurringPreview = await stripe.invoices.createPreview(
        recurringPreviewParams,
      );
      signal.throwIfAborted();
      const recurringLines = await listCompleteInvoiceLines(
        stripe,
        recurringPreview,
        signal,
      );
      return deferredConcurrencyPreviewResponse({
        item,
        currentQuantity,
        targetQuantity,
        recurringPreview,
        recurringLines,
      });
    }

    const increase = await previewConcurrencyIncrease(
      stripe,
      {
        subscription,
        items,
        currentQuantity,
        targetQuantity,
        recurringPreviewParams: args.quote
          ? { ...recurringPreviewParams, ...discountExpansion() }
          : recurringPreviewParams,
        schedulePreparation,
        prorationTimestamp,
      },
      signal,
    );
    return withPromotionAvailability(increase, subscription, item, args.quote);
  },
);

function concurrencyChangeTargetQuantity(
  args: Pick<StripeConcurrencySubscriptionChangeArgs, "mode" | "quantity">,
  currentQuantity: number,
): number | null {
  const targetQuantity =
    args.mode === "increase" ? currentQuantity + args.quantity : args.quantity;
  if (
    !Number.isSafeInteger(targetQuantity) ||
    targetQuantity < 1 ||
    targetQuantity > CONCURRENCY_SUBSCRIPTION_QUANTITY_MAX ||
    (args.mode === "reduce" && targetQuantity > currentQuantity)
  ) {
    return null;
  }
  return targetQuantity;
}

async function applyImmediateConcurrencySubscriptionChange(
  stripe: StripeClient,
  args: {
    readonly subscription: StripeSubscription;
    readonly item: NonNullable<ReturnType<typeof concurrencySubscriptionItem>>;
    readonly targetQuantity: number;
    readonly paymentMethod: BillingPurchasePaymentMethod | undefined;
  },
  signal: AbortSignal,
): Promise<StripeConcurrencySubscriptionChangeResult> {
  if (args.targetQuantity === args.item.quantity) {
    return {
      ok: true,
      response: { status: "completed", hostedInvoiceUrl: null },
      subscription: { ...args.subscription, schedule: null },
    };
  }

  if (args.paymentMethod) {
    await setStripeSubscriptionPaymentMethod(
      stripe,
      args.subscription.id,
      args.paymentMethod,
      signal,
    );
  }

  const updatedSubscription = await stripe.subscriptions.update(
    args.subscription.id,
    {
      items: [{ id: args.item.id, quantity: args.targetQuantity }],
      payment_behavior: "pending_if_incomplete",
      proration_behavior: "always_invoice",
      proration_date: Math.floor(nowDate().getTime() / 1000),
      expand: ["latest_invoice"],
    },
  );
  signal.throwIfAborted();
  return {
    ok: true,
    response: await appliedConcurrencyChangeResponse(
      stripe,
      updatedSubscription,
      args.targetQuantity,
      signal,
    ),
    subscription: updatedSubscription,
  };
}

async function appliedPendingConcurrencyChange(
  stripe: StripeClient,
  subscription: StripeSubscription,
  targetQuantity: number,
  signal: AbortSignal,
): Promise<StripeConcurrencySubscriptionChangeResult | null> {
  if (!subscription.pending_update) {
    return null;
  }
  const pendingItem = concurrencySubscriptionItem(
    subscription.pending_update.subscription_items ?? [],
  );
  return pendingItem?.quantity === targetQuantity
    ? {
        ok: true,
        response: await appliedConcurrencyChangeResponse(
          stripe,
          subscription,
          targetQuantity,
          signal,
        ),
        subscription,
      }
    : { ok: false, reason: "pending_update" };
}

async function applyConcurrencyToPreparedSchedule(
  stripe: StripeClient,
  args: {
    readonly subscription: StripeSubscription;
    readonly item: NonNullable<ReturnType<typeof concurrencySubscriptionItem>>;
    readonly targetQuantity: number;
    readonly schedule: AvailableConcurrencySchedule;
  },
  signal: AbortSignal,
): Promise<StripeConcurrencySubscriptionChangeResult | null> {
  if (
    (args.schedule.kind !== "plan" && args.schedule.kind !== "shared") ||
    args.targetQuantity < args.item.quantity
  ) {
    return null;
  }
  const applied = await applyConcurrencyToAttachedSchedule(
    stripe,
    {
      subscription: args.subscription,
      scheduleId: args.schedule.id,
      schedule: args.schedule.schedule,
      priceId: args.item.priceId,
      targetQuantity: args.targetQuantity,
      prorationBehavior:
        args.targetQuantity > args.item.quantity ? "always_invoice" : "none",
      ...(args.schedule.kind === "plan"
        ? { planEndsAt: args.schedule.endsAt }
        : {}),
    },
    signal,
  );
  return {
    ok: true,
    response: applied.response,
    subscription: applied.subscription,
  };
}

const applyStripeConcurrencySubscriptionChange$ = command(
  async (
    { set },
    args: StripeConcurrencySubscriptionChangeArgs,
    signal: AbortSignal,
  ): Promise<StripeConcurrencySubscriptionChangeResult> => {
    const stripe = getStripeClient();
    const subscription = await stripe.subscriptions.retrieve(
      args.subscriptionId,
      { expand: ["latest_invoice"] },
    );
    signal.throwIfAborted();
    const item = requiredConcurrencySubscriptionItem(subscription.items.data);
    const stripeItem = concurrencyPriceItem(subscription.items.data);
    if (!stripeItem) {
      throw new Error(
        "Concurrency subscription has no active concurrency item",
      );
    }
    const targetQuantity = concurrencyChangeTargetQuantity(args, item.quantity);
    if (targetQuantity === null) {
      return { ok: false, reason: "invalid_quantity" };
    }

    const pendingChange = await appliedPendingConcurrencyChange(
      stripe,
      subscription,
      targetQuantity,
      signal,
    );
    if (pendingChange) {
      return pendingChange;
    }
    const schedulePreparation = await set(
      prepareConcurrencySchedule$,
      {
        orgId: args.orgId,
        subscription,
        hasScheduledConcurrencyChange: args.hasScheduledConcurrencyChange,
      },
      signal,
    );
    if (!schedulePreparation.ok) {
      return { ok: false, reason: "pending_update" };
    }
    if (
      targetQuantity === item.quantity &&
      !args.hasScheduledConcurrencyChange
    ) {
      return {
        ok: true,
        response: { status: "completed", hostedInvoiceUrl: null },
        subscription,
      };
    }

    if (
      targetQuantity < item.quantity &&
      planEndsBeforeDeferredConcurrencyChange(
        subscription,
        stripeItem,
        schedulePreparation,
      )
    ) {
      return { ok: false, reason: "plan_ending" };
    }

    const scheduledChange = await applyConcurrencyToPreparedSchedule(
      stripe,
      {
        subscription,
        item,
        targetQuantity,
        schedule: schedulePreparation,
      },
      signal,
    );
    if (scheduledChange) {
      return scheduledChange;
    }

    if (targetQuantity < item.quantity) {
      const effectiveAt = await schedulePreparedConcurrencyReduction(
        {
          stripe,
          subscription,
          schedule: schedulePreparation,
          item,
          targetQuantity,
        },
        signal,
      );
      return {
        ok: true,
        response: {
          status: "completed",
          hostedInvoiceUrl: null,
          effectiveAt: effectiveAt.toISOString(),
        },
        subscription,
      };
    }

    if (schedulePreparation.kind !== "none") {
      await stripe.subscriptionSchedules.release(schedulePreparation.id, {
        preserve_cancel_date: true,
      });
      signal.throwIfAborted();
    }
    return await applyImmediateConcurrencySubscriptionChange(
      stripe,
      {
        subscription,
        item,
        targetQuantity,
        paymentMethod: args.paymentMethod,
      },
      signal,
    );
  },
);

export const previewConcurrencySubscriptionChange$ = command(
  async (
    { set },
    args: ConcurrencySubscriptionChangeArgs,
    signal: AbortSignal,
  ): Promise<PreviewConcurrencySubscriptionChangeResult> => {
    const subscription = await set(
      findActiveConcurrencySubscription$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (!subscription) {
      return { ok: false, reason: "not_found" };
    }
    if (subscription.cancelAtPeriodEnd) {
      return { ok: false, reason: "canceling" };
    }
    return await set(
      previewStripeConcurrencySubscriptionChange$,
      {
        ...args,
        mode: "absolute",
        hasScheduledConcurrencyChange: subscription.scheduledQuantity !== null,
      },
      signal,
    );
  },
);

export const changeConcurrencySubscription$ = command(
  async (
    { set },
    args: ConfirmedConcurrencySubscriptionChangeArgs,
    signal: AbortSignal,
  ): Promise<ChangeConcurrencySubscriptionResult> => {
    const subscription = await set(
      findActiveConcurrencySubscription$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (!subscription) {
      return { ok: false, reason: "not_found" };
    }
    if (subscription.cancelAtPeriodEnd) {
      return { ok: false, reason: "canceling" };
    }
    const result = await set(
      applyStripeConcurrencySubscriptionChange$,
      {
        orgId: args.orgId,
        subscriptionId: args.subscriptionId,
        quantity: args.quantity,
        mode: "absolute",
        hasScheduledConcurrencyChange: subscription.scheduledQuantity !== null,
        paymentMethod: args.paymentMethod,
      },
      signal,
    );
    if (result.ok) {
      if (result.response.status === "checkout_required") {
        throw new Error(
          "Stripe concurrency change unexpectedly required Checkout",
        );
      }
      const scheduled =
        args.quantity < subscription.quantity &&
        result.response.effectiveAt !== undefined;
      // Stripe has already applied the change, so the local schedule is
      // written unconditionally: a concurrent subscription.updated webhook
      // rewriting this row must not turn an applied change into a 409.
      await set(writeDb$)
        .update(orgConcurrencySubscriptions)
        .set({
          scheduledSlots: scheduled ? args.quantity : null,
          scheduledChangeAt:
            scheduled && result.response.effectiveAt
              ? new Date(result.response.effectiveAt)
              : null,
          updatedAt: concurrencySubscriptionUpdatedAt(nowDate()),
        })
        .where(
          and(
            eq(orgConcurrencySubscriptions.orgId, args.orgId),
            eq(
              orgConcurrencySubscriptions.stripeSubscriptionId,
              args.subscriptionId,
            ),
          ),
        );
      signal.throwIfAborted();
    }
    return result;
  },
);

export const cancelConcurrencySubscription$ = command(
  async (
    { set },
    args: ConcurrencySubscriptionArgs,
    signal: AbortSignal,
  ): Promise<CancelConcurrencySubscriptionResult> => {
    const subscription = await set(
      findActiveConcurrencySubscription$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (!subscription) {
      return { ok: false, reason: "not_found" };
    }
    const stripe = getStripeClient();
    const stripeSubscription = await stripe.subscriptions.retrieve(
      args.subscriptionId,
    );
    signal.throwIfAborted();
    if (subscriptionHasUnrelatedConcurrencyItems(stripeSubscription)) {
      const schedulePreparation = await set(
        prepareConcurrencySchedule$,
        {
          orgId: args.orgId,
          subscription: stripeSubscription,
          hasScheduledConcurrencyChange:
            subscription.scheduledQuantity !== null,
        },
        signal,
      );
      if (!schedulePreparation.ok) {
        return { ok: false, reason: "pending_update" };
      }
      const item = concurrencySubscriptionItem(stripeSubscription.items.data);
      if (!item) {
        throw new Error(
          "Concurrency subscription has no active concurrency item",
        );
      }
      const stripeItem = concurrencyPriceItem(stripeSubscription.items.data);
      if (!stripeItem) {
        throw new Error(
          "Concurrency subscription has no active concurrency item",
        );
      }
      if (
        planEndsBeforeDeferredConcurrencyChange(
          stripeSubscription,
          stripeItem,
          schedulePreparation,
        )
      ) {
        return { ok: false, reason: "plan_ending" };
      }
      if (schedulePreparation.kind === "shared") {
        await scheduleConcurrencyOnSharedSchedule(
          stripe,
          {
            subscription: stripeSubscription,
            scheduleId: schedulePreparation.id,
            schedule: schedulePreparation.schedule,
            priceId: item.priceId,
            targetQuantity: 0,
          },
          signal,
        );
      } else {
        await scheduleConcurrencyChange(stripeSubscription, 0, signal);
      }
    } else {
      await stripe.subscriptions.update(args.subscriptionId, {
        cancel_at_period_end: true,
      });
    }
    signal.throwIfAborted();

    // Stripe has already scheduled the cancellation; publish it locally
    // without a row-version guard so a concurrent webhook rewrite cannot turn
    // an applied cancellation into a 409.
    await set(writeDb$)
      .update(orgConcurrencySubscriptions)
      .set({
        cancelAtPeriodEnd: true,
        scheduledSlots: null,
        scheduledChangeAt: null,
        updatedAt: concurrencySubscriptionUpdatedAt(nowDate()),
      })
      .where(
        and(
          eq(orgConcurrencySubscriptions.orgId, args.orgId),
          eq(
            orgConcurrencySubscriptions.stripeSubscriptionId,
            args.subscriptionId,
          ),
        ),
      );
    signal.throwIfAborted();

    return {
      ok: true,
      currentPeriodEnd: subscription.currentPeriodEnd?.toISOString() ?? null,
    };
  },
);

type RestoreConcurrencyStripeResult =
  "restored" | "not_found" | "pending_update" | "plan_ending";

const restoreScheduledConcurrencyChange$ = command(
  async (
    { set },
    args: ConcurrencySubscriptionArgs & {
      readonly quantity: number;
      readonly shared: boolean;
      readonly subscription: StripeSubscription;
    },
    signal: AbortSignal,
  ): Promise<RestoreConcurrencyStripeResult> => {
    const stripe = getStripeClient();
    const stripeSubscription = args.subscription;
    const item = concurrencySubscriptionItem(stripeSubscription.items.data);
    if (!item) {
      return "not_found";
    }

    const scheduleId = stripeObjectId(stripeSubscription.schedule);
    if (!scheduleId) {
      if (item.quantity !== args.quantity) {
        return "not_found";
      }
      return "restored";
    }
    if (!args.shared) {
      await stripe.subscriptionSchedules.release(scheduleId, {
        preserve_cancel_date: true,
      });
      signal.throwIfAborted();
      return "restored";
    }

    const schedule = await stripe.subscriptionSchedules.retrieve(scheduleId);
    signal.throwIfAborted();
    const owner = await set(
      concurrencyScheduleOwner$,
      {
        orgId: args.orgId,
        subscriptionId: stripeSubscription.id,
        schedule,
      },
      signal,
    );
    signal.throwIfAborted();
    if (owner === "plan") {
      const planEndsAt = await set(
        planConcurrencyEnd$,
        { orgId: args.orgId, schedule },
        signal,
      );
      signal.throwIfAborted();
      if (planEndsAt === null) {
        return "plan_ending";
      }
      await applyConcurrencyToAttachedSchedule(
        stripe,
        {
          subscription: stripeSubscription,
          scheduleId,
          schedule,
          priceId: item.priceId,
          targetQuantity: args.quantity,
          prorationBehavior: "none",
          planEndsAt,
        },
        signal,
      );
      return "restored";
    }
    if (owner === "shared") {
      await applyConcurrencyToAttachedSchedule(
        stripe,
        {
          subscription: stripeSubscription,
          scheduleId,
          schedule,
          priceId: item.priceId,
          targetQuantity: args.quantity,
          prorationBehavior: "none",
        },
        signal,
      );
    } else {
      await stripe.subscriptionSchedules.release(scheduleId, {
        preserve_cancel_date: true,
      });
    }
    return "restored";
  },
);

export const restoreConcurrencySubscription$ = command(
  async (
    { set },
    args: ConcurrencySubscriptionArgs,
    signal: AbortSignal,
  ): Promise<CancelConcurrencySubscriptionResult> => {
    const subscription = await set(
      findActiveConcurrencySubscription$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (
      !subscription ||
      (!subscription.cancelAtPeriodEnd &&
        subscription.scheduledQuantity === null)
    ) {
      return { ok: false, reason: "not_found" };
    }

    const stripe = getStripeClient();
    const stripeSubscription = await stripe.subscriptions.retrieve(
      args.subscriptionId,
    );
    signal.throwIfAborted();
    const shared = subscriptionHasUnrelatedConcurrencyItems(stripeSubscription);
    if (shared || subscription.scheduledQuantity !== null) {
      const stripeResult = await set(
        restoreScheduledConcurrencyChange$,
        {
          ...args,
          quantity: subscription.quantity,
          shared,
          subscription: stripeSubscription,
        },
        signal,
      );
      if (stripeResult !== "restored") {
        return { ok: false, reason: stripeResult };
      }
    } else {
      await stripe.subscriptions.update(args.subscriptionId, {
        cancel_at_period_end: false,
      });
    }
    signal.throwIfAborted();

    // Stripe has applied the restore; record it as main did, without a
    // row-version guard that a concurrent webhook rewrite would trip.
    const db = set(writeDb$);
    await db
      .update(orgConcurrencySubscriptions)
      .set({
        cancelAtPeriodEnd: false,
        scheduledSlots: null,
        scheduledChangeAt: null,
        updatedAt: concurrencySubscriptionUpdatedAt(nowDate()),
      })
      .where(
        and(
          eq(orgConcurrencySubscriptions.orgId, args.orgId),
          eq(
            orgConcurrencySubscriptions.stripeSubscriptionId,
            args.subscriptionId,
          ),
        ),
      );
    signal.throwIfAborted();

    return {
      ok: true,
      currentPeriodEnd: subscription.currentPeriodEnd?.toISOString() ?? null,
    };
  },
);
