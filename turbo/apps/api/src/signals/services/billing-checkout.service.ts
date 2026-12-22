import { randomUUID } from "node:crypto";

import { command } from "ccstate";
import type {
  ConcurrencySubscriptionChangePreviewResponse,
  CreditPurchaseConfirmResponse,
  CreditPurchasePreviewResponse,
  UsagePackUsd,
} from "@okouai/api-contracts/contracts/billing";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { and, eq, sql } from "drizzle-orm";
import {
  iso,
  literal,
  number,
  object,
  string,
  uuid,
  url as zUrl,
  type infer as zInfer,
} from "zod";

import { env } from "../../lib/env";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import {
  getStripeClient,
  stripeErrorInfo,
  type StripeClient,
  type StripeCheckoutSessionCreateParams,
  type StripeInvoice,
  type StripeMetadataParam,
} from "../external/stripe-client";
import { settle } from "../utils";
import { getOrCreateStripeCustomer$ } from "./billing-customer.service";
import {
  addStripeConcurrencySubscriptionItem$,
  type ConcurrencyQuote,
  previewStripeConcurrencySubscriptionChange$,
} from "./billing-concurrency-subscription.service";
import { isInvoiceGrantStatus } from "./org-plan-entitlement-read.service";
import { stripePreviewMetadata } from "./stripe-preview-metadata.service";
import { completeBillingOperationInvoice } from "./billing-operation-invoice.service";
import {
  createBillingPreviewToken,
  parseBillingPreviewToken,
} from "./billing-purchase-preview-token.service";
import {
  resolveBillingPurchaseRoute,
  stripeBillingPurchasePaymentParams,
  type BillingPurchasePaymentMethod,
} from "./billing-payment-method.service";
import {
  discountExpansion,
  discountSummary,
  expandedLatestInvoice,
  purchaseDiscountAmount,
  resolvePurchasePromotion,
  stripeObjectId,
  stripeSubscriptionWillEnd,
  stripeTimestampDate,
} from "./stripe-billing-helpers";

interface CompleteCheckoutSessionArgs {
  readonly orgId: string;
  readonly sessionId: string;
}

type CheckoutCompletionResult =
  | {
      readonly status: "completed";
      readonly paidInvoice: StripeInvoice | null;
    }
  | {
      readonly status: "paid_invoice_ready";
      readonly paidInvoice: StripeInvoice;
    }
  | { readonly status: "pending" }
  | { readonly status: "expired" }
  | { readonly status: "customer_mismatch" }
  | {
      readonly status: "tier_conflict";
      readonly currentTier: string | null;
      readonly targetTier: SubscriptionCheckoutTier;
    };

interface CreateCreditCheckoutSessionArgs {
  readonly orgId: string;
  readonly credits: number;
  readonly successUrl: string;
  readonly cancelUrl: string;
  readonly checkoutIdempotencyKey?: string;
  readonly purchaseCreatedAt?: string;
}

interface PreviewExistingBillingCreditPurchaseArgs {
  readonly orgId: string;
  readonly credits: number;
  readonly allowPromotionCodes: boolean;
  readonly promotionCode?: string;
  readonly successUrl: string;
  readonly cancelUrl: string;
}

type ConfirmExistingBillingCreditPurchaseResult =
  | {
      readonly status: "confirmed";
      readonly response: CreditPurchaseConfirmResponse;
    }
  | { readonly status: "invalid_preview" }
  | { readonly status: "billing_unavailable" };

interface StartConcurrencyPurchaseArgs {
  readonly quote?: ConcurrencyQuote;
  readonly orgId: string;
  readonly quantity: number;
  readonly priceId: string;
  readonly successUrl: string;
  readonly paymentMethod?: BillingPurchasePaymentMethod;
}

type StartConcurrencyPurchaseResult =
  | { readonly ok: true; readonly url: string }
  | {
      readonly ok: false;
      readonly reason:
        | "invalid_quantity"
        | "missing_plan_subscription"
        | "pending_update"
        | "plan_ending";
    };

type PreviewInitialConcurrencyPurchaseResult =
  | {
      readonly ok: true;
      readonly preview: ConcurrencySubscriptionChangePreviewResponse;
    }
  | {
      readonly ok: false;
      readonly reason:
        | "invalid_quantity"
        | "missing_plan_subscription"
        | "not_found"
        | "canceling"
        | "no_change"
        | "pending_update"
        | "plan_ending";
    };

const CREDITS_PER_DOLLAR = 1000;
const CREDIT_PURCHASE_PREVIEW_TTL_MS = 15 * 60 * 1000;
const CREDIT_PURCHASE_PREVIEW_LINE_METADATA_KEY = "credit_purchase_preview_id";
const STRIPE_SUBSCRIPTION_PRICE_TIERS = ["pro", "team"] as const;
export type SubscriptionCheckoutTier =
  (typeof STRIPE_SUBSCRIPTION_PRICE_TIERS)[number];
export type BillingSubscriptionTier = SubscriptionCheckoutTier;

export const orgPlanSubscriptionId$ = command(
  async (
    { get },
    orgId: string,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = get(db$);
    const [plan] = await db
      .select({
        stripeSubscriptionId: orgPlanEntitlements.stripeSubscriptionId,
      })
      .from(orgPlanEntitlements)
      .where(eq(orgPlanEntitlements.orgId, orgId))
      .limit(1);
    signal.throwIfAborted();
    return plan?.stripeSubscriptionId ?? null;
  },
);

const creditPurchasePreviewTokenBase = object({
  purchaseId: uuid(),
  orgId: string().min(1),
  customerId: string().min(1),
  paymentMethodId: string().min(1),
  priceId: string().min(1),
  quantity: number().int().positive(),
  credits: number().int().positive(),
  amountCents: number().int().nonnegative(),
  currency: string().length(3),
  successUrl: zUrl().optional(),
  cancelUrl: zUrl().optional(),
  expiresAt: iso.datetime(),
});

// A reader that cannot check the reviewed discount must reject the quote.
const discountedCreditPurchaseToken = creditPurchasePreviewTokenBase.extend({
  version: literal(2),
  discountCents: number().int().nonnegative(),
});
const creditPurchasePreviewTokenSchema = creditPurchasePreviewTokenBase
  .extend({ version: literal(1), couponId: string().min(1).nullable() })
  .or(discountedCreditPurchaseToken.extend({ couponId: string().min(1) }))
  .or(
    discountedCreditPurchaseToken.extend({
      promotionCodeId: string().min(1),
      promotionCode: string().min(1),
    }),
  );

type CreditPurchasePreviewToken = zInfer<
  typeof creditPurchasePreviewTokenSchema
>;

function purchasePreviewCreatedAt(preview: {
  readonly expiresAt: string;
}): string {
  return new Date(
    Date.parse(preview.expiresAt) - CREDIT_PURCHASE_PREVIEW_TTL_MS,
  ).toISOString();
}

function legacyPriceIdsForTier(
  tier: SubscriptionCheckoutTier,
): readonly string[] | undefined {
  switch (tier) {
    case "pro": {
      return env("OKOU_PRICE_PRO");
    }
    case "team": {
      return env("OKOU_PRICE_TEAM");
    }
  }
}

function usagePackPlanPriceIdsForTier(
  tier: SubscriptionCheckoutTier,
): readonly string[] | undefined {
  switch (tier) {
    case "pro": {
      return env("OKOU_PRICE_USAGE_PACK_PLAN_PRO");
    }
    case "team": {
      return env("OKOU_PRICE_USAGE_PACK_PLAN_TEAM");
    }
  }
}

function knownPriceIdsForTier(
  tier: SubscriptionCheckoutTier,
): readonly string[] {
  return [
    ...(legacyPriceIdsForTier(tier) ?? []),
    ...(usagePackPlanPriceIdsForTier(tier) ?? []),
  ];
}

/** Legacy prices remain available only for existing-subscription management. */
export function activeLegacyPlanPriceId(): string | undefined {
  return legacyPriceIdsForTier("pro")?.[0];
}

export function activeUsagePackPlanPriceId(
  tier: SubscriptionCheckoutTier,
): string | undefined {
  return usagePackPlanPriceIdsForTier(tier)?.[0];
}

function usagePackPriceIds(usagePackUsd: UsagePackUsd): readonly string[] {
  switch (usagePackUsd) {
    case 20: {
      return env("OKOU_PRICE_USAGE_PACK_20") ?? [];
    }
    case 50: {
      return env("OKOU_PRICE_USAGE_PACK_50") ?? [];
    }
    case 100: {
      return env("OKOU_PRICE_USAGE_PACK_100") ?? [];
    }
    case 200: {
      return env("OKOU_PRICE_USAGE_PACK_200") ?? [];
    }
  }
}

export function activeUsagePackPriceId(
  usagePackUsd: UsagePackUsd,
): string | undefined {
  return usagePackPriceIds(usagePackUsd)[0];
}

export function usagePackUsdForKnownPriceId(
  priceId: string,
): UsagePackUsd | null {
  for (const usagePackUsd of [20, 50, 100, 200] as const) {
    if (usagePackPriceIds(usagePackUsd).includes(priceId)) {
      return usagePackUsd;
    }
  }
  return null;
}

export function isUsagePackPlanPriceId(priceId: string): boolean {
  return STRIPE_SUBSCRIPTION_PRICE_TIERS.some((tier) => {
    return usagePackPlanPriceIdsForTier(tier)?.includes(priceId) ?? false;
  });
}

export function tierForKnownPriceId(
  priceId: string,
): SubscriptionCheckoutTier | null {
  for (const tier of STRIPE_SUBSCRIPTION_PRICE_TIERS) {
    if (knownPriceIdsForTier(tier).includes(priceId)) {
      return tier;
    }
  }
  return null;
}

interface BillingPlanPriceItem {
  readonly price: { readonly id: string };
}

export function tierForKnownPlanPrice(
  price: BillingPlanPriceItem["price"],
): BillingSubscriptionTier | null {
  return tierForKnownPriceId(price.id);
}

export function knownBillingPlanPriceItem<
  T extends { readonly price?: { readonly id?: string } },
>(items: readonly T[]): (T & BillingPlanPriceItem) | undefined {
  return items.find((item): item is T & BillingPlanPriceItem => {
    return (
      typeof item.price?.id === "string" &&
      tierForKnownPlanPrice({ id: item.price.id }) !== null
    );
  });
}

export function knownBillingPlanPeriodEnd(
  items: readonly {
    readonly price?: { readonly id?: string };
    readonly current_period_end?: number | null;
  }[],
): Date | null {
  return stripeTimestampDate(
    knownBillingPlanPriceItem(items)?.current_period_end,
  );
}

function tierFromPriceId(priceId: string): SubscriptionCheckoutTier {
  const tier = tierForKnownPriceId(priceId);
  if (tier) {
    return tier;
  }
  throw new Error(`Unknown Stripe price ID: ${priceId}`);
}

function billingTierRank(tier: string | null | undefined): number {
  switch (tier) {
    case "team": {
      return 2;
    }
    case "pro": {
      return 1;
    }
    case "limited-free-1":
    default: {
      return 0;
    }
  }
}

function billingTierLabel(tier: string | null | undefined): string {
  switch (tier) {
    case "team": {
      return "Team";
    }
    case "pro": {
      return "Pro";
    }
    case "limited-free-1": {
      return "Free";
    }
    default: {
      return tier ?? "Free";
    }
  }
}

export function isSameTierPlanGrant(
  metadata:
    | {
        readonly stripeSubscriptionId: string | null;
        readonly tier: string | null;
        readonly subscriptionStatus: string | null;
      }
    | undefined,
  targetTier: SubscriptionCheckoutTier,
): boolean {
  return (
    metadata?.stripeSubscriptionId === null &&
    isInvoiceGrantStatus(metadata.subscriptionStatus) &&
    metadata.tier === targetTier
  );
}

export function checkoutWouldReplaceWithSameOrLowerTier(args: {
  readonly currentTier: string | null | undefined;
  readonly targetTier: BillingSubscriptionTier;
}): boolean {
  return billingTierRank(args.currentTier) >= billingTierRank(args.targetTier);
}

export function checkoutTierConflictMessage(args: {
  readonly currentTier: string | null | undefined;
  readonly targetTier: BillingSubscriptionTier;
}): string {
  return `Cannot create ${billingTierLabel(args.targetTier)} checkout while current tier is ${billingTierLabel(args.currentTier)}; use billing management to change plans`;
}

export function activeCustomCreditUnitPriceId(): string | undefined {
  return env("OKOU_PRICE_CUSTOM_CREDIT_UNIT");
}

function createCreditPurchasePreviewToken(
  payload: CreditPurchasePreviewToken,
): string {
  return createBillingPreviewToken(payload);
}

function parseCreditPurchasePreviewToken(
  token: string,
): CreditPurchasePreviewToken | null {
  return parseBillingPreviewToken(token, creditPurchasePreviewTokenSchema);
}

interface ExistingCreditBilling {
  readonly customerId: string;
  readonly subscriptionId: string | null;
}

const existingCreditBilling$ = command(
  async (
    { get },
    orgId: string,
    signal: AbortSignal,
  ): Promise<ExistingCreditBilling | null> => {
    const db = get(db$);
    const [org] = await db
      .select({
        customerId: orgMetadata.stripeCustomerId,
        subscriptionId: orgMetadata.stripeSubscriptionId,
      })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, orgId))
      .limit(1);
    signal.throwIfAborted();
    if (!org?.customerId) {
      return null;
    }
    return {
      customerId: org.customerId,
      subscriptionId: org.subscriptionId,
    };
  },
);

async function existingCreditCouponId(
  stripe: StripeClient,
  customerId: string,
  signal: AbortSignal,
): Promise<string | null> {
  const customer = await stripe.customers.retrieve(customerId);
  signal.throwIfAborted();
  if ("deleted" in customer && customer.deleted) {
    return null;
  }
  return stripeObjectId(customer.discount?.source.coupon);
}

function creditPurchaseDiscountSource(
  couponId: string | null,
  promotion: Awaited<ReturnType<typeof resolvePurchasePromotion>>,
) {
  if (promotion) {
    return {
      version: 2 as const,
      promotionCodeId: promotion.id,
      promotionCode: promotion.code,
    };
  }
  return couponId
    ? { version: 2 as const, couponId }
    : { version: 1 as const, couponId: null };
}

function creditPurchaseDiscounts(
  source:
    { readonly couponId: string | null } | { readonly promotionCodeId: string },
) {
  if ("promotionCodeId" in source) {
    return [{ promotion_code: source.promotionCodeId }];
  }
  return source.couponId ? [{ coupon: source.couponId }] : "";
}

function assertCreditPurchasePreviewLine(
  invoice: StripeInvoice,
  purchaseId: string,
): void {
  const hasLine = invoice.lines.data.some((candidate) => {
    return (
      candidate.metadata?.[CREDIT_PURCHASE_PREVIEW_LINE_METADATA_KEY] ===
      purchaseId
    );
  });
  if (!hasLine) {
    throw new Error("Stripe credit purchase preview is missing its line item");
  }
}

function creditPurchasePayableAmount(invoice: StripeInvoice): number {
  const amount = invoice.amount_due;
  if (!Number.isSafeInteger(amount) || amount < 0) {
    throw new Error("Stripe credit purchase invoice has an invalid amount");
  }
  return amount;
}

function creditPurchaseDiscountDisplay(
  invoice: StripeInvoice,
  allowPromotionCodes: boolean,
  promotion: Awaited<ReturnType<typeof resolvePurchasePromotion>>,
) {
  const summary = discountSummary(invoice);
  if (!promotion) {
    return !allowPromotionCodes || summary.appliedDiscounts?.length
      ? summary
      : { promotionCodesEnabled: true as const };
  }
  const { appliedDiscounts, subtotalCents } = summary;
  const reduction = appliedDiscounts?.[0];
  if (
    !reduction ||
    appliedDiscounts?.length !== 1 ||
    subtotalCents === undefined ||
    subtotalCents < 0
  ) {
    return null;
  }
  return {
    promotionCodesEnabled: true as const,
    promotion: {
      code: promotion.code,
      percentOff: promotion.percentOff,
      duration: promotion.duration,
      months: promotion.months,
      subtotalCents,
      discountCents: reduction.amountCents,
    },
  };
}

export const previewExistingBillingCreditPurchase$ = command(
  async (
    { set },
    args: PreviewExistingBillingCreditPurchaseArgs,
    signal: AbortSignal,
  ): Promise<CreditPurchasePreviewResponse | null> => {
    const billing = await set(existingCreditBilling$, args.orgId, signal);
    signal.throwIfAborted();
    if (!billing) {
      return null;
    }

    const stripe = getStripeClient();
    const route = await resolveBillingPurchaseRoute(
      {
        stripe,
        customerId: billing.customerId,
        subscriptionId: billing.subscriptionId,
      },
      signal,
    );
    if (route.kind === "checkout") {
      return null;
    }
    const promotion = args.promotionCode
      ? await resolvePurchasePromotion(
          stripe,
          billing.customerId,
          args.promotionCode,
        )
      : null;
    signal.throwIfAborted();
    if (args.promotionCode && !promotion) {
      return null;
    }
    const couponId = promotion
      ? null
      : await existingCreditCouponId(stripe, billing.customerId, signal);
    const discount = creditPurchaseDiscountSource(couponId, promotion);

    const priceId = activeCustomCreditUnitPriceId();
    if (!priceId) {
      throw new Error("Custom credit price not configured");
    }
    const quantity = Math.ceil(args.credits / CREDITS_PER_DOLLAR);
    const credits = quantity * CREDITS_PER_DOLLAR;
    const purchaseId = randomUUID();
    const result = await settle(
      stripe.invoices.createPreview({
        // Keep this preview independent from the customer's active subscription.
        // Passing the subscribed customer would make `next` include renewal lines,
        // while confirmation creates a standalone invoice for this credit item.
        preview_mode: "next",
        discounts: creditPurchaseDiscounts(discount),
        ...(couponId ? discountExpansion() : {}),
        invoice_items: [
          {
            price: priceId,
            quantity,
            metadata: {
              [CREDIT_PURCHASE_PREVIEW_LINE_METADATA_KEY]: purchaseId,
            },
          },
        ],
      }),
      signal,
    );
    if (!result.ok) {
      if (
        promotion &&
        stripeErrorInfo(result.error)?.type === "StripeInvalidRequestError"
      ) {
        return null;
      }
      throw result.error;
    }
    const invoice = result.value;
    if (invoice.currency.length !== 3) {
      throw new Error("Stripe credit purchase preview has an invalid currency");
    }
    assertCreditPurchasePreviewLine(invoice, purchaseId);
    const amountCents = creditPurchasePayableAmount(invoice);
    const display = creditPurchaseDiscountDisplay(
      invoice,
      args.allowPromotionCodes && !couponId,
      promotion,
    );
    if (!display) {
      return null;
    }
    const expiresAt = new Date(
      nowDate().getTime() + CREDIT_PURCHASE_PREVIEW_TTL_MS,
    ).toISOString();
    const payload: CreditPurchasePreviewToken = {
      ...(discount.version === 2
        ? { ...discount, discountCents: purchaseDiscountAmount(invoice) }
        : discount),
      purchaseId,
      orgId: args.orgId,
      customerId: route.customerId,
      paymentMethodId: route.paymentMethodId,
      priceId,
      quantity,
      credits,
      amountCents,
      currency: invoice.currency,
      successUrl: args.successUrl,
      cancelUrl: args.cancelUrl,
      expiresAt,
    };
    return {
      status: "preview",
      ...display,
      credits,
      amountCents,
      currency: invoice.currency,
      expiresAt,
      previewToken: createCreditPurchasePreviewToken(payload),
    };
  },
);

async function finalizeCreditPurchaseInvoice(
  stripe: StripeClient,
  invoice: StripeInvoice,
  preview: CreditPurchasePreviewToken,
  signal: AbortSignal,
): Promise<StripeInvoice | null> {
  if (invoice.status !== "draft") {
    return invoice;
  }
  // A balance can cover a missing discount and settle at finalization.
  // Check the discount itself while the draft can still be discarded.
  if (
    preview.version === 2 &&
    purchaseDiscountAmount(invoice) !== preview.discountCents
  ) {
    await discardChangedCreditPurchaseInvoice(
      stripe,
      invoice,
      preview.purchaseId,
      signal,
    );
    return null;
  }
  const finalized = await stripe.invoices.finalizeInvoice(
    invoice.id,
    {},
    { idempotencyKey: `credit-purchase:${preview.purchaseId}:finalize` },
  );
  signal.throwIfAborted();
  return finalized;
}

async function discardChangedCreditPurchaseInvoice(
  stripe: StripeClient,
  invoice: StripeInvoice,
  purchaseId: string,
  signal: AbortSignal,
): Promise<void> {
  if (invoice.status === "draft") {
    await stripe.invoices.del(
      invoice.id,
      {},
      { idempotencyKey: `credit-purchase:${purchaseId}:delete` },
    );
    signal.throwIfAborted();
    return;
  }
  if (invoice.status === "open" || invoice.status === "uncollectible") {
    await stripe.invoices.voidInvoice(
      invoice.id,
      {},
      { idempotencyKey: `credit-purchase:${purchaseId}:void` },
    );
    signal.throwIfAborted();
    return;
  }
  if (invoice.status !== "void") {
    throw new Error("Changed credit purchase invoice could not be discarded");
  }
}

async function createCreditPurchaseInvoice(
  stripe: StripeClient,
  preview: CreditPurchasePreviewToken,
  paymentMethod: BillingPurchasePaymentMethod,
  signal: AbortSignal,
): Promise<StripeInvoice | null> {
  if ("promotionCodeId" in preview) {
    const promotion = await resolvePurchasePromotion(
      stripe,
      preview.customerId,
      preview.promotionCode,
    );
    signal.throwIfAborted();
    if (promotion?.id !== preview.promotionCodeId) {
      return null;
    }
  }

  const metadata: StripeMetadataParam = {
    purpose: "credit_purchase",
    type: "credit_purchase",
    orgId: preview.orgId,
    creditsAmountMode: "amount_subtotal",
    requestedCreditsAmount: String(preview.credits),
    creditPurchaseId: preview.purchaseId,
    purchaseCreatedAt: purchasePreviewCreatedAt(preview),
    ...stripePreviewMetadata(),
  };
  const created = await settle(
    stripe.invoices.create(
      {
        customer: preview.customerId,
        auto_advance: false,
        ...stripeBillingPurchasePaymentParams(paymentMethod),
        discounts: creditPurchaseDiscounts(preview),
        metadata,
      },
      { idempotencyKey: `credit-purchase:${preview.purchaseId}:invoice` },
    ),
    signal,
  );
  if (!created.ok) {
    if (
      preview.version === 2 &&
      stripeErrorInfo(created.error)?.type === "StripeInvalidRequestError"
    ) {
      return null;
    }
    throw created.error;
  }
  return created.value;
}

export const confirmExistingBillingCreditPurchase$ = command(
  async (
    { set },
    orgId: string,
    previewToken: string,
    signal: AbortSignal,
  ): Promise<ConfirmExistingBillingCreditPurchaseResult> => {
    const preview = parseCreditPurchasePreviewToken(previewToken);
    if (
      !preview ||
      preview.orgId !== orgId ||
      new Date(preview.expiresAt) <= nowDate() ||
      preview.priceId !== activeCustomCreditUnitPriceId()
    ) {
      return { status: "invalid_preview" };
    }

    const billing = await set(existingCreditBilling$, orgId, signal);
    signal.throwIfAborted();
    if (!billing || billing.customerId !== preview.customerId) {
      return { status: "billing_unavailable" };
    }
    const stripe = getStripeClient();
    const route = await resolveBillingPurchaseRoute(
      {
        stripe,
        customerId: billing.customerId,
        subscriptionId: billing.subscriptionId,
      },
      signal,
    );
    if (route.kind === "checkout") {
      if (preview.version === 2) {
        return { status: "invalid_preview" };
      }
      if (!preview.successUrl || !preview.cancelUrl) {
        return { status: "billing_unavailable" };
      }
      const checkoutUrl = await set(
        createCreditCheckoutSession$,
        {
          orgId,
          credits: preview.credits,
          successUrl: preview.successUrl,
          cancelUrl: preview.cancelUrl,
          checkoutIdempotencyKey: `credit-purchase:${preview.purchaseId}:checkout`,
          purchaseCreatedAt: purchasePreviewCreatedAt(preview),
        },
        signal,
      );
      return {
        status: "confirmed",
        response: { status: "checkout_required", checkoutUrl },
      };
    }
    if (
      route.customerId !== preview.customerId ||
      route.paymentMethodId !== preview.paymentMethodId
    ) {
      return { status: "invalid_preview" };
    }
    const invoice = await createCreditPurchaseInvoice(
      stripe,
      preview,
      route,
      signal,
    );
    if (!invoice) {
      return { status: "invalid_preview" };
    }
    await stripe.invoiceItems.create(
      {
        invoice: invoice.id,
        customer: preview.customerId,
        pricing: { price: preview.priceId },
        quantity: preview.quantity,
        description: `Credit top-up: ${preview.credits.toLocaleString()} credits`,
        metadata: {
          [CREDIT_PURCHASE_PREVIEW_LINE_METADATA_KEY]: preview.purchaseId,
        },
      },
      { idempotencyKey: `credit-purchase:${preview.purchaseId}:invoice-item` },
    );
    signal.throwIfAborted();
    const draftInvoice = await stripe.invoices.retrieve(invoice.id);
    signal.throwIfAborted();
    assertCreditPurchasePreviewLine(draftInvoice, preview.purchaseId);
    const confirmedInvoice = await finalizeCreditPurchaseInvoice(
      stripe,
      draftInvoice,
      preview,
      signal,
    );
    if (!confirmedInvoice) {
      return { status: "invalid_preview" };
    }
    const confirmedAmountCents = creditPurchasePayableAmount(confirmedInvoice);
    // Customer balance can settle the invoice during finalization. A paid
    // invoice is irreversible and its webhook already owns the credit grant.
    if (
      confirmedInvoice.status !== "paid" &&
      (confirmedInvoice.currency !== preview.currency ||
        confirmedAmountCents !== preview.amountCents)
    ) {
      await discardChangedCreditPurchaseInvoice(
        stripe,
        confirmedInvoice,
        preview.purchaseId,
        signal,
      );
      return { status: "invalid_preview" };
    }
    return {
      status: "confirmed",
      response: await completeBillingOperationInvoice(
        stripe,
        confirmedInvoice,
        `credit:${preview.purchaseId}`,
        signal,
        { payOpenInvoice: true },
      ),
    };
  },
);

function checkoutInvoiceResult(
  invoice: StripeInvoice | null,
): CheckoutCompletionResult {
  return invoice?.status === "paid"
    ? { status: "paid_invoice_ready", paidInvoice: invoice }
    : { status: "pending" };
}

export const completeCheckoutSession$ = command(
  async (
    { get, set },
    args: CompleteCheckoutSessionArgs,
    signal: AbortSignal,
  ): Promise<CheckoutCompletionResult> => {
    const [org] = await get(db$)
      .select({
        stripeCustomerId: orgMetadata.stripeCustomerId,
        stripeSubscriptionId: orgMetadata.stripeSubscriptionId,
        tier: orgMetadata.tier,
        subscriptionStatus: orgMetadata.subscriptionStatus,
        billingSnapshot: sql`${orgMetadata}::text`.mapWith(pgTextDecoder),
      })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, args.orgId))
      .limit(1);
    signal.throwIfAborted();

    const stripe = getStripeClient();
    const session = await stripe.checkout.sessions.retrieve(args.sessionId);
    signal.throwIfAborted();

    const customerId = stripeObjectId(session.customer);
    if (!org || !customerId || customerId !== org.stripeCustomerId) {
      return { status: "customer_mismatch" };
    }

    if (session.status === "expired") {
      return { status: "expired" };
    }

    if (session.status !== "complete" || session.mode !== "subscription") {
      return { status: "pending" };
    }

    const subscriptionId = stripeObjectId(session.subscription);
    if (!subscriptionId) {
      return { status: "pending" };
    }

    const subscription = await stripe.subscriptions.retrieve(subscriptionId, {
      expand: ["latest_invoice"],
    });
    signal.throwIfAborted();

    const priceId = knownBillingPlanPriceItem(subscription.items.data)?.price
      .id;
    if (!priceId) {
      return { status: "pending" };
    }

    const tier = tierFromPriceId(priceId);
    const latestInvoice = expandedLatestInvoice(subscription);
    if (isUsagePackPlanPriceId(priceId) && isSameTierPlanGrant(org, tier)) {
      // Let invoice settlement bind the subscription atomically. A provisional
      // binding would make a retry look paid because the grant already has this tier.
      return checkoutInvoiceResult(latestInvoice);
    }
    if (
      org.stripeSubscriptionId !== subscription.id &&
      checkoutWouldReplaceWithSameOrLowerTier({
        currentTier: org.tier,
        targetTier: tier,
      })
    ) {
      return {
        status: "tier_conflict",
        currentTier: org.tier,
        targetTier: tier,
      };
    }
    const alreadyPaidSubscription =
      org.stripeSubscriptionId === subscription.id && org.tier === tier;

    const published = await set(writeDb$)
      .update(orgMetadata)
      .set({
        stripeSubscriptionId: subscription.id,
        subscriptionStatus: subscription.status,
        cancelAtPeriodEnd: stripeSubscriptionWillEnd(subscription),
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(orgMetadata.orgId, args.orgId),
          eq(orgMetadata.stripeCustomerId, customerId),
          eq(sql`${orgMetadata}::text`, org.billingSnapshot),
        ),
      );
    signal.throwIfAborted();
    if (!published.rowCount) {
      // Checkout/provider reads happen outside the write. A newer billing
      // transition owns the binding; the client can retry from current state.
      return { status: "pending" };
    }

    if (alreadyPaidSubscription) {
      return { status: "completed", paidInvoice: latestInvoice };
    }
    return checkoutInvoiceResult(latestInvoice);
  },
);

export const createCreditCheckoutSession$ = command(
  async (
    { set },
    args: CreateCreditCheckoutSessionArgs,
    signal: AbortSignal,
  ): Promise<string> => {
    const customerId = await set(
      getOrCreateStripeCustomer$,
      { orgId: args.orgId },
      signal,
    );
    signal.throwIfAborted();

    const stripe = getStripeClient();
    const customer = await stripe.customers.retrieve(customerId);
    signal.throwIfAborted();
    const customerCoupon =
      "discount" in customer ? customer.discount?.source.coupon : null;
    const customerCouponId =
      typeof customerCoupon === "string" ? customerCoupon : customerCoupon?.id;
    const baseMetadata = {
      purpose: "credit_purchase",
      orgId: args.orgId,
      purchaseCreatedAt: args.purchaseCreatedAt ?? nowDate().toISOString(),
      ...stripePreviewMetadata(),
    };
    const customCreditUnitPriceId = activeCustomCreditUnitPriceId();
    if (!customCreditUnitPriceId) {
      throw new Error("Custom credit price not configured");
    }
    const unitQuantity = Math.ceil(args.credits / CREDITS_PER_DOLLAR);
    const metadata: StripeMetadataParam = {
      ...baseMetadata,
      creditsAmountMode: "amount_subtotal",
      requestedCreditsAmount: String(args.credits),
    };
    const params: StripeCheckoutSessionCreateParams = {
      mode: "payment",
      customer: customerId,
      line_items: [{ price: customCreditUnitPriceId, quantity: unitQuantity }],
      ...(customerCouponId
        ? { discounts: [{ coupon: customerCouponId }] }
        : { allow_promotion_codes: true }),
      invoice_creation: {
        enabled: true,
        invoice_data: {
          metadata: {
            type: "credit_purchase",
            ...metadata,
          },
        },
      },
      success_url: args.successUrl,
      cancel_url: args.cancelUrl,
      payment_intent_data: {
        setup_future_usage: "off_session",
        metadata: {
          type: "credit_purchase",
          ...metadata,
        },
      },
      metadata,
    };
    const session = args.checkoutIdempotencyKey
      ? await stripe.checkout.sessions.create(params, {
          idempotencyKey: args.checkoutIdempotencyKey,
        })
      : await stripe.checkout.sessions.create(params);
    signal.throwIfAborted();

    if (!session.url) {
      throw new Error("Stripe checkout session did not return a URL");
    }
    return session.url;
  },
);

export const previewInitialConcurrencyPurchase$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly priceId: string;
      readonly quantity: number;
    },
    signal: AbortSignal,
  ): Promise<PreviewInitialConcurrencyPurchaseResult> => {
    const subscriptionId = await set(
      orgPlanSubscriptionId$,
      args.orgId,
      signal,
    );
    signal.throwIfAborted();
    if (!subscriptionId) {
      return { ok: false, reason: "missing_plan_subscription" };
    }
    return await set(
      previewStripeConcurrencySubscriptionChange$,
      {
        orgId: args.orgId,
        subscriptionId,
        priceId: args.priceId,
        quantity: args.quantity,
        hasScheduledConcurrencyChange: false,
      },
      signal,
    );
  },
);

export const startConcurrencyPurchase$ = command(
  async (
    { set },
    args: StartConcurrencyPurchaseArgs,
    signal: AbortSignal,
  ): Promise<StartConcurrencyPurchaseResult> => {
    const subscriptionId = await set(
      orgPlanSubscriptionId$,
      args.orgId,
      signal,
    );
    signal.throwIfAborted();
    if (!subscriptionId) {
      return { ok: false, reason: "missing_plan_subscription" };
    }

    const result = await set(
      addStripeConcurrencySubscriptionItem$,
      {
        orgId: args.orgId,
        subscriptionId,
        priceId: args.priceId,
        quantity: args.quantity,
        quote: args.quote,
        paymentMethod: args.paymentMethod,
      },
      signal,
    );
    if (!result.ok) {
      return result;
    }
    return {
      ok: true,
      url:
        result.response.status === "pending_payment"
          ? result.response.hostedInvoiceUrl
          : args.successUrl,
    };
  },
);
