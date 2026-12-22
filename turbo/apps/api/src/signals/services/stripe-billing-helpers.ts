import type { AppliedDiscount } from "@okouai/api-contracts/contracts/billing";
import type {
  StripeClient,
  StripeInvoice,
  StripeInvoiceLine,
  StripePriceRecurring,
  StripeSchedulePhase,
  StripeSchedulePhaseDiscountParam,
  StripeSchedulePhaseItemParam,
  StripeSchedulePhaseParam,
  StripeSubscriptionSchedule,
} from "../external/stripe-client";

const STRIPE_INVOICE_LINE_PAGE_SIZE = 100;

interface StripeObjectIdInput {
  readonly id: string;
}

export interface StripeInvoiceLineLike {
  readonly id?: string;
  readonly amount?: number | null;
  readonly subtotal?: number | null;
  readonly proration?: boolean | null;
  readonly price?: { readonly id: string } | null;
  readonly pricing?: {
    readonly price_details?: {
      readonly price?: string | StripeObjectIdInput | null;
    } | null;
  } | null;
  readonly parent?: {
    readonly type?: string | null;
    readonly subscription_item_details?: {
      readonly proration?: boolean | null;
    } | null;
    readonly invoice_item_details?: {
      readonly proration?: boolean | null;
    } | null;
  } | null;
  readonly discount_amounts?: readonly { readonly amount: number }[] | null;
  readonly taxes?:
    | readonly {
        readonly tax_behavior: string;
        readonly amount: number;
      }[]
    | null;
}

export interface UsagePackPeriodSubscriptionInput {
  readonly items: {
    readonly data: readonly {
      readonly id?: string;
      readonly price: {
        readonly id: string;
        readonly recurring?: StripePriceRecurring | null;
      };
      readonly discounts?: UsagePackPeriodSubscriptionInput["discounts"];
      readonly quantity?: number | null;
      readonly current_period_start?: number | null;
      readonly current_period_end?: number | null;
    }[];
  };
  readonly discounts?:
    readonly (string | StripeObjectIdInput | null | undefined)[] | null;
}

export function stripeObjectId(
  value: string | StripeObjectIdInput | null | undefined,
): string | null {
  return typeof value === "string" ? value : (value?.id ?? null);
}

export function unixDate(value: number | null | undefined): Date | null {
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value <= 0) {
    return null;
  }
  return new Date(value * 1000);
}

export function stripeTimestampDate(
  value: number | null | undefined,
): Date | null {
  return typeof value === "number" ? new Date(value * 1000) : null;
}

export function stripeSubscriptionCancelAt(subscription: {
  readonly cancel_at?: number | null;
}): Date | null {
  return stripeTimestampDate(subscription.cancel_at);
}

export function stripeSubscriptionWillEnd(subscription: {
  readonly cancel_at_period_end?: boolean | null;
  readonly cancel_at?: number | null;
}): boolean {
  return (
    subscription.cancel_at_period_end === true ||
    (subscription.cancel_at !== null && subscription.cancel_at !== undefined)
  );
}

export function expandedLatestInvoice<
  T extends StripeObjectIdInput,
>(subscription: { readonly latest_invoice?: string | T | null }): T | null {
  return subscription.latest_invoice &&
    typeof subscription.latest_invoice !== "string"
    ? subscription.latest_invoice
    : null;
}

export function latestInvoiceId(subscription: {
  readonly latest_invoice?: string | StripeObjectIdInput | null;
}): string | null {
  return stripeObjectId(subscription.latest_invoice);
}

export function invoiceSubscriptionId(invoice: {
  readonly parent?: {
    readonly subscription_details?: {
      readonly subscription?: string | StripeObjectIdInput | null;
    } | null;
  } | null;
}): string | null {
  return stripeObjectId(invoice.parent?.subscription_details?.subscription);
}

export function safeInvoiceAmount(
  invoice: { readonly amount_due: number; readonly currency: string },
  errorMessage: string,
): number {
  if (
    !Number.isSafeInteger(invoice.amount_due) ||
    invoice.amount_due < 0 ||
    invoice.currency.length !== 3
  ) {
    throw new Error(errorMessage);
  }
  return invoice.amount_due;
}

export function invoiceLinePriceId(line: StripeInvoiceLineLike): string | null {
  return (
    line.price?.id ?? stripeObjectId(line.pricing?.price_details?.price ?? null)
  );
}

export function invoiceLineAmount(line: StripeInvoiceLineLike): number | null {
  const amount = line.subtotal ?? line.amount;
  return typeof amount === "number" && Number.isSafeInteger(amount)
    ? amount
    : null;
}

export function invoiceLineDiscountTotal(line: StripeInvoiceLineLike): number {
  return (line.discount_amounts ?? []).reduce((total, discount) => {
    return total + discount.amount;
  }, 0);
}

export function invoiceLineExclusiveTax(line: StripeInvoiceLineLike): number {
  return (line.taxes ?? []).reduce((total, tax) => {
    return tax.tax_behavior === "exclusive" ? total + tax.amount : total;
  }, 0);
}

export function invoiceLineAmountWithTax(
  line: StripeInvoiceLineLike & { readonly amount: number },
  options: {
    readonly subtractDiscounts?: boolean;
    readonly rejectNegative?: boolean;
    readonly errorMessage: string;
  },
): number {
  const discountAmount = options.subtractDiscounts
    ? invoiceLineDiscountTotal(line)
    : 0;
  const amount = line.amount - discountAmount + invoiceLineExclusiveTax(line);
  if (!Number.isSafeInteger(amount) || (options.rejectNegative && amount < 0)) {
    throw new Error(options.errorMessage);
  }
  return amount;
}

export function invoiceLineIsProration(line: StripeInvoiceLineLike): boolean {
  if (line.parent?.type === "subscription_item_details") {
    return (
      line.parent.subscription_item_details?.proration ??
      line.proration ??
      false
    );
  }
  if (line.parent?.type === "invoice_item_details") {
    return (
      line.parent.invoice_item_details?.proration ?? line.proration ?? false
    );
  }
  return line.proration ?? false;
}

export async function listCompleteInvoiceLines(
  stripe: StripeClient,
  invoice: StripeInvoice,
  signal: AbortSignal,
): Promise<readonly StripeInvoiceLine[]> {
  if (!invoice.lines.has_more) {
    return invoice.lines.data;
  }
  const lines: StripeInvoiceLine[] = [];
  let startingAfter: string | undefined;
  while (true) {
    const page = await stripe.invoices.listLineItems(invoice.id, {
      limit: STRIPE_INVOICE_LINE_PAGE_SIZE,
      ...(startingAfter ? { starting_after: startingAfter } : {}),
    });
    signal.throwIfAborted();
    lines.push(...page.data);
    if (!page.has_more) {
      return lines;
    }
    const last = page.data.at(-1);
    if (!last?.id) {
      throw new Error(
        `Stripe invoice ${invoice.id} returned an incomplete line-item page`,
      );
    }
    startingAfter = last.id;
  }
}

interface PaidInvoicePaymentIntent {
  readonly id: string;
  readonly amountPaidCents: number;
}

export function paidInvoicePaymentIntent(
  invoice: StripeInvoice,
  errorMessage: string,
): PaidInvoicePaymentIntent | null {
  const payment = invoice.payments?.data.find((candidate) => {
    return (
      candidate.status === "paid" && candidate.payment.type === "payment_intent"
    );
  });
  if (!payment) {
    return null;
  }
  const id = stripeObjectId(payment.payment.payment_intent ?? null);
  if (
    !id ||
    !Number.isSafeInteger(payment.amount_paid) ||
    (payment.amount_paid ?? -1) < 0
  ) {
    throw new Error(errorMessage);
  }
  return { id, amountPaidCents: payment.amount_paid ?? 0 };
}

export function subscriptionPhaseItem(
  item: UsagePackPeriodSubscriptionInput["items"]["data"][number],
): StripeSchedulePhaseItemParam {
  const discounts = subscriptionPhaseDiscounts(item);
  return {
    price: item.price.id,
    quantity: item.quantity ?? 1,
    ...(discounts.length ? { discounts } : {}),
  };
}

export function subscriptionPhaseItems(
  subscription: UsagePackPeriodSubscriptionInput,
): StripeSchedulePhaseItemParam[] {
  return subscription.items.data.map(subscriptionPhaseItem);
}

export function subscriptionPhaseDiscounts(
  subscription: Pick<UsagePackPeriodSubscriptionInput, "discounts">,
): StripeSchedulePhaseDiscountParam[] {
  return (subscription.discounts ?? []).flatMap((discount) => {
    const id = stripeObjectId(discount);
    return id ? [{ discount: id }] : [];
  });
}

export function phaseWithDiscounts(
  phase: StripeSchedulePhaseParam,
  discounts: readonly StripeSchedulePhaseDiscountParam[],
): StripeSchedulePhaseParam {
  return discounts.length === 0
    ? phase
    : { ...phase, discounts: [...discounts] };
}

export function recurringPriceDuration(
  recurring: StripePriceRecurring | null | undefined,
  errorMessage: string,
): StripePriceRecurring {
  if (!recurring) {
    throw new Error(errorMessage);
  }
  return {
    interval: recurring.interval,
    interval_count: recurring.interval_count,
  };
}

function schedulePhaseDiscounts(
  discounts: NonNullable<StripeSchedulePhase["discounts"]>,
): StripeSchedulePhaseDiscountParam[] {
  return discounts.map((discount) => {
    const discountId = stripeObjectId(discount.discount);
    if (discountId) {
      return { discount: discountId };
    }
    const couponId = stripeObjectId(discount.coupon);
    if (couponId) {
      return { coupon: couponId };
    }
    const promotionCodeId = stripeObjectId(discount.promotion_code);
    if (promotionCodeId) {
      return { promotion_code: promotionCodeId };
    }
    throw new Error(
      "Stripe subscription schedule phase has an invalid discount",
    );
  });
}

type StripeMetadataSanitizer = (
  metadata: Readonly<Record<string, string>>,
) => Record<string, string>;

export function schedulePhaseItem(
  item: NonNullable<StripeSchedulePhase["items"]>[number],
  sanitizeMetadata?: StripeMetadataSanitizer,
): StripeSchedulePhaseItemParam {
  const price = stripeObjectId(item.price);
  const quantity = item.quantity ?? 1;
  if (!price || !Number.isSafeInteger(quantity) || quantity < 1) {
    throw new Error("Stripe subscription schedule phase has invalid items");
  }
  const discounts = schedulePhaseDiscounts(item.discounts ?? []);
  const taxRates = (item.tax_rates ?? []).map((taxRate) => {
    const id = stripeObjectId(taxRate);
    if (!id) {
      throw new Error(
        "Stripe subscription schedule item has an invalid tax rate",
      );
    }
    return id;
  });
  return {
    price,
    quantity,
    ...(discounts.length > 0 ? { discounts } : {}),
    ...(item.metadata
      ? {
          metadata: sanitizeMetadata
            ? sanitizeMetadata(item.metadata)
            : { ...item.metadata },
        }
      : {}),
    ...(taxRates.length > 0 ? { tax_rates: taxRates } : {}),
  };
}

export function schedulePhaseItems(
  phase: StripeSchedulePhase,
  sanitizeMetadata?: StripeMetadataSanitizer,
): StripeSchedulePhaseItemParam[] {
  if (!phase.items || phase.items.length === 0) {
    throw new Error("Stripe subscription schedule phase has no items");
  }
  return phase.items.map((item) => {
    return schedulePhaseItem(item, sanitizeMetadata);
  });
}

export function scheduleEndBehavior(
  schedule: StripeSubscriptionSchedule,
  unsafeMessage = "Stripe subscription schedule cannot be safely updated",
): "cancel" | "release" {
  if (
    schedule.end_behavior !== "cancel" &&
    schedule.end_behavior !== "release"
  ) {
    throw new Error(unsafeMessage);
  }
  return schedule.end_behavior;
}

export function currentAndFutureSchedulePhases(
  schedule: StripeSubscriptionSchedule,
  unsafeMessage = "Stripe subscription schedule cannot be safely updated",
): readonly StripeSchedulePhase[] {
  const currentPhase = schedule.current_phase;
  scheduleEndBehavior(schedule, unsafeMessage);
  if (!currentPhase) {
    throw new Error(unsafeMessage);
  }
  const currentPhaseIndex = schedule.phases.findIndex((phase) => {
    return (
      phase.start_date === currentPhase.start_date &&
      phase.end_date === currentPhase.end_date
    );
  });
  if (currentPhaseIndex === -1) {
    throw new Error("Stripe subscription schedule lost its current phase");
  }
  const phases = schedule.phases.slice(currentPhaseIndex);
  if (
    phases.length === 0 ||
    phases.some((phase) => {
      return (phase.add_invoice_items?.length ?? 0) > 0;
    })
  ) {
    throw new Error(unsafeMessage);
  }
  return phases;
}

export function schedulePhaseParamWithItems(
  phase: StripeSchedulePhase,
  args: {
    readonly startDate?: number;
    readonly endDate?: number;
    readonly duration?: StripePriceRecurring;
    readonly items: readonly StripeSchedulePhaseItemParam[];
    readonly allowOpenEnd?: boolean;
    readonly sanitizeMetadata?: StripeMetadataSanitizer;
  },
): StripeSchedulePhaseParam {
  const startDate = args.startDate ?? phase.start_date;
  if (
    (!args.allowOpenEnd &&
      (args.endDate === undefined) === (args.duration === undefined)) ||
    (args.endDate !== undefined && args.endDate <= startDate)
  ) {
    throw new Error("Stripe subscription schedule has an invalid phase");
  }
  const discounts = schedulePhaseDiscounts(phase.discounts ?? []);
  const metadata = phase.metadata;
  return phaseWithDiscounts(
    {
      start_date: startDate,
      ...(args.duration !== undefined
        ? { duration: args.duration }
        : { end_date: args.endDate }),
      ...(phase.currency ? { currency: phase.currency } : {}),
      items: [...args.items],
      ...(metadata
        ? {
            metadata: args.sanitizeMetadata
              ? args.sanitizeMetadata(metadata)
              : { ...metadata },
          }
        : {}),
      proration_behavior: phase.proration_behavior ?? "none",
    },
    discounts,
  );
}

export function releaseTwoPhaseScheduleParams(args: {
  readonly subscription: UsagePackPeriodSubscriptionInput;
  readonly period: { readonly start: number; readonly end: number };
  readonly nextDuration: StripePriceRecurring;
  readonly nextItems: readonly StripeSchedulePhaseItemParam[];
}): {
  readonly end_behavior: "release";
  readonly proration_behavior: "none";
  readonly phases: StripeSchedulePhaseParam[];
} {
  const discounts = subscriptionPhaseDiscounts(args.subscription);
  return {
    end_behavior: "release",
    proration_behavior: "none",
    phases: [
      phaseWithDiscounts(
        {
          start_date: args.period.start,
          end_date: args.period.end,
          items: subscriptionPhaseItems(args.subscription),
          proration_behavior: "none",
        },
        discounts,
      ),
      phaseWithDiscounts(
        {
          start_date: args.period.end,
          duration: args.nextDuration,
          items: [...args.nextItems],
          proration_behavior: "none",
        },
        discounts,
      ),
    ],
  };
}

function canRedeemOnChange(
  candidate: Awaited<
    ReturnType<StripeClient["promotionCodes"]["list"]>
  >["data"][number],
  redeemBy: number | null | undefined,
  effectiveAt: number,
) {
  return (
    typeof candidate.restrictions?.minimum_amount !== "number" &&
    !candidate.restrictions?.first_time_transaction &&
    Math.min(candidate.expires_at ?? Infinity, redeemBy ?? Infinity) >
      effectiveAt
  );
}

export async function resolvePurchasePromotion(
  stripe: StripeClient,
  customerId: string,
  code: string,
  subscriptionChangeAt?: number,
) {
  const params = {
    code,
    active: true as const,
    limit: 1,
    expand: ["data.promotion.coupon"],
  };
  const [customer, codes] = await Promise.all([
    stripe.customers.retrieve(customerId),
    stripe.promotionCodes.list(params),
  ]);
  // An explicit subscription discount overrides the inherited customer discount.
  if (customer.deleted || customer.discount) {
    return null;
  }
  let candidate = codes.data[0];
  if (
    candidate?.customer &&
    stripeObjectId(candidate.customer) !== customerId
  ) {
    const scoped = await stripe.promotionCodes.list({
      ...params,
      customer: customerId,
    });
    candidate = scoped.data[0];
  }
  const coupon = candidate?.promotion.coupon;
  if (
    !candidate ||
    (candidate.customer && stripeObjectId(candidate.customer) !== customerId) ||
    !coupon ||
    typeof coupon === "string" ||
    !coupon.valid
  ) {
    return null;
  }
  if (
    subscriptionChangeAt !== undefined &&
    !canRedeemOnChange(candidate, coupon.redeem_by, subscriptionChangeAt)
  ) {
    return null;
  }
  return {
    id: candidate.id,
    ...(coupon.percent_off ? { percentOff: coupon.percent_off } : {}),
    code: candidate.code,
    duration: coupon.duration,
    months: coupon.duration_in_months,
  };
}

export function purchaseDiscounts(id: string | undefined) {
  return id ? { discounts: [{ promotion_code: id }] } : {};
}

export function purchaseDiscountAmount(invoice: StripeInvoice) {
  return (
    invoice.total_discount_amounts?.reduce((total, discount) => {
      return total + discount.amount;
    }, 0) ?? 0
  );
}

export function discountExpansion() {
  return { expand: ["total_discount_amounts.discount.source.coupon"] };
}

// Item discounts and invoice discounts share Stripe discount IDs. Only show
// amounts allocated to the lines represented by the surrounding UI.
export function appliedInvoiceDiscounts(
  invoice: StripeInvoice,
  lines?: readonly StripeInvoiceLine[],
): AppliedDiscount[] {
  const totals = invoice.total_discount_amounts ?? [];
  const amounts = new Map<string | null, number>();
  const entries = lines
    ? lines.flatMap((line) => {
        return line.discount_amounts ?? [];
      })
    : totals;
  for (const entry of entries) {
    const id = stripeObjectId(entry.discount);
    amounts.set(id, (amounts.get(id) ?? 0) + entry.amount);
  }
  const result: AppliedDiscount[] = [];
  for (const [id, amountCents] of amounts) {
    if (amountCents <= 0) {
      continue;
    }
    const discount = totals.find((entry) => {
      return stripeObjectId(entry.discount) === id;
    })?.discount;
    const coupon =
      typeof discount === "object" ? discount.source?.coupon : null;
    if (coupon && typeof coupon !== "string") {
      result.push({
        amountCents,
        ...(coupon.name ? { name: coupon.name } : {}),
        ...(coupon.percent_off ? { percentOff: coupon.percent_off } : {}),
        duration: coupon.duration,
        ...(coupon.duration_in_months
          ? { months: coupon.duration_in_months }
          : {}),
      });
    } else {
      result.push({ amountCents });
    }
  }
  return result;
}

export function discountSummary(
  invoice: StripeInvoice | null,
  lines?: readonly StripeInvoiceLine[],
): { appliedDiscounts?: AppliedDiscount[]; subtotalCents?: number } {
  const appliedDiscounts = invoice
    ? appliedInvoiceDiscounts(invoice, lines)
    : [];
  if (!appliedDiscounts.length) {
    return {};
  }
  const subtotalCents = lines
    ? lines.reduce((total, line) => {
        return total + line.amount;
      }, 0)
    : invoice?.subtotal;
  return {
    appliedDiscounts,
    ...(typeof subtotalCents === "number" ? { subtotalCents } : {}),
  };
}
