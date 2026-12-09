import { usagePackCreditGrants } from "@okouai/db/schema/usage-pack-credit-grant";
import {
  billingLegacyPlanInvoiceReferences,
  billingTaskInvoiceOffers,
  billingPlanGrantReceipts,
} from "@okouai/db/schema/billing-invoice-grant";
import { notifyInvoiceRewardChanged } from "../external/realtime";
import {
  priorTaskReward,
  taskCompletionIdentity,
  type TaskInvoicePayment,
} from "./invoice-task-receipt";
import {
  invoiceGrantPrice,
  taskInvoiceIdentity,
  registeredInvoiceGrant,
  subscriptionIdFromInvoice,
  type InvoiceInput,
  type InvoiceLineInput,
  type PlanGrantInvoiceDetails,
  type InvoiceGrantDetails,
  type MemberGrantInvoiceDetails,
  type OrgGrantInvoiceDetails,
  type BundledMemberCredits,
  autoRechargeNeverExpiresAt,
  creditPurchaseExpiresAt,
  CREDIT_PURCHASE_EXPIRES_AT_METADATA_KEY,
  customerIdFromInvoice,
  invoiceLinePriceId,
} from "./stripe-invoice-contract";
import { createLegacyInvoiceReader } from "./legacy-invoice-grant";
import { env } from "../../lib/env";
import { syncOrgMemberLimit$ } from "./org-member-limit.service";
import { getStartedTaskPayments } from "@okouai/db/schema/get-started-task";
import { refreshGetStartedTask$ } from "./get-started-task-facts.service";
import {
  legacyPlanSubscriptionEntitlementPublication,
  trialShorteningWhere,
  unpreparedLegacyPlanTrialLots,
  legacyPlanTrialLotMembership,
} from "./legacy-plan-subscription-publication";
import {
  canceledPlanEntitlementConflictValues,
  canceledPlanEntitlementInsertSql,
  canceledPlanEntitlementProjection,
} from "./subscription-deletion-projection";
import { publishLegacyPlanInvoice$ } from "./legacy-plan-invoice.service";
import {
  monthlyCreditsForTier,
  legacyPlanInvoiceAdmission,
  type LegacyPlanInvoice,
} from "./legacy-plan-invoice";
import {
  areDuplicateInitialPurchases,
  refundDuplicateSubscriptionInvoice,
} from "./billing-duplicate-subscription.service";
import { retireMarketingMetadata } from "../../lib/marketing-metadata";
import {
  invoiceUsagePackCreditGrantSql,
  type InvoiceUsagePackCreditGrant,
} from "./usage-pack-credit-grant-sql";
import {
  orgCreditInvoiceGrantSql,
  pendingOrgCreditExpirationQuery,
  requireNoPendingOrgCreditExpiration,
} from "./org-credit-expiration";
import { grantPurchasedOrgCredits$ } from "./org-credit-grant.service";
import { grantPaidFriendReferralRewards$ } from "./friend-referrals.service";
import { orgTierSchema } from "@okouai/api-contracts/contracts/orgs";
import { expireOrgCredits$ } from "./org-credit-expiration.service";
import { creditExpiresRecord } from "@okouai/db/schema/credit-expires-record";
import { orgConcurrencyEntitlements } from "@okouai/db/schema/org-concurrency-entitlement";
import { orgConcurrencySubscriptions } from "@okouai/db/schema/org-concurrency-subscription";
import { orgMetadataCanonicalWrites } from "@okouai/db/operations/org-metadata-canonical-write";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import {
  usagePackAllocationChanges,
  usagePackSubscriptions,
} from "@okouai/db/schema/usage-pack-subscription";
import { command } from "ccstate";
import { and, eq, exists, gt, isNull, or, sql, type SQL } from "drizzle-orm";

import {
  pgBooleanDecoder,
  pgIntegerDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { uuid } from "zod";
import { clerk$ } from "../external/clerk";
import { waitUntil } from "../context/wait-until";
import { db$, writeDb$, type Db } from "../external/db";
import {
  getStripeClient,
  isStripeResourceMissingError,
  listAllStripeSubscriptions,
  type StripeCheckoutSession,
  type StripeInvoice,
  type StripePaymentIntent,
  type StripeSubscription,
  type StripeWebhookEvent,
} from "../external/stripe-client";
import { settle } from "../utils";
import {
  checkoutTierConflictMessage,
  checkoutWouldReplaceWithSameOrLowerTier,
  isUsagePackPlanPriceId,
  knownBillingPlanPriceItem,
  type BillingSubscriptionTier,
  tierForKnownPlanPrice,
} from "./billing-checkout.service";
import { isCurrentStripePreviewMetadata } from "./stripe-preview-metadata.service";
import {
  subscriptionScheduleCancellationEnd,
  subscriptionScheduleId,
} from "./stripe-subscription-schedules.service";
import { downgradeSubscription$ } from "./billing-downgrade.service";
import {
  BILLING_DOWNGRADE_PURPOSE,
  BILLING_PURCHASE_PURPOSE,
  BILLING_RESTORE_PURPOSE,
} from "./billing-payment-method.service";
import { restoreSubscription$ } from "./billing-restore.service";
import { publishBillingChangedForOrg$ } from "./billing-realtime.service";
import { pickOrgQueuedChatThreads$ } from "./pick-chat-run.service";
import {
  CONCURRENCY_SUBSCRIPTION_PURPOSE,
  isConcurrencyPriceId,
} from "./org-concurrency-entitlements.service";
import { disableIneligibleWorkflowWebhookAutomationsForOrg$ } from "./workflow-webhook-automation-entitlement.service";
import { orgPlanEntitlementValues } from "./org-plan-entitlements.service";
import {
  handleUsagePackCheckoutCompleted$,
  handleUsagePackInvoicePaid$,
  handleUsagePackSubscriptionCreated$,
  handleUsagePackSubscriptionDeleted$,
  handleUsagePackSubscriptionUpdated$,
} from "./usage-pack-subscription.service";
import {
  handleUsagePackInvitationCheckoutFailed$,
  handleUsagePackInvitationCheckoutPaid$,
  handleUsagePackInvitationInvoicePaid$,
  handleUsagePackInvitationPaymentIntentSucceeded$,
} from "./usage-pack-invitation-purchase.service";
import {
  handleUsagePackMigrationInvoicePaid$,
  handleUsagePackMigrationSubscriptionUpdated$,
  retireCanceledUsagePackMigrations$,
} from "./usage-pack-subscription-migration.service";

import { concurrencySubscriptionUpdatedAt } from "./concurrency-subscription-write";
import {
  archivedSubscriptionHasSurvivingComponents,
  archivedSubscriptionHasSurvivingPlan,
  isArchivedBillingMetadata,
  survivingStripeBillingInvoiceLines,
} from "./archived-billing-components";

const L = logger("WebhookStripe");
const historicalPlanSource = "stripe_atom_grant";
const historicalPlanInvoiceField = "atomPlanInvoiceId";
// Only this compatibility boundary knows the persisted fields, Price and wallet keys of pre-cutover invoices.
const {
  legacyDayGrantCreditExpiresAt,
  readLegacyInvoiceGrant,
  isLegacyGrantInvoice,
  legacyGrantInvoiceLine,
  removeExcludedLegacyGrantMetadata,
  legacyTaskInvoiceMetadata,
  legacyWorkspaceCreditInvoice,
  legacyMemberInvoiceId,
} = createLegacyInvoiceReader({
  priceId: () => {
    return env("ATOM_GRANT_PRICE") ?? null;
  },
  purpose: "atom_grant",
  expiryKey: "atomGrantExpiresAt",
  entitlementSource: "atom_entitlement",
  redemptionSource: "atom_redeem_code",
  memberCreditSource: "atom_usage_pack_credits",
  workspaceCreditSource: "atom_workspace_reward",
  taskIssuer: "marketing",
  bundledCreditKey: "atom-redeem-usage-pack",
  memberCreditKey: "atom-usage-pack",
});

type BillingDowngradeCheckoutTargetTier = "limited-free-1" | "pro";
const CANCELED_SUBSCRIPTION_TARGET_TIER = "limited-free-1";

type ClerkClient = ReturnType<typeof clerk$.read>;

interface CheckoutSessionInput {
  readonly id: string;
  readonly invoice?: string | { readonly id: string } | null;
  readonly subscription: string | { readonly id: string } | null;
  readonly customer: string | { readonly id: string } | null;
  readonly payment_intent?: string | { readonly id: string } | null;
  readonly metadata: Record<string, string> | null;
  readonly mode?: string | null;
  readonly setup_intent?:
    | string
    | {
        readonly id: string;
        readonly payment_method?: string | { readonly id: string } | null;
      }
    | null;
  readonly amount_subtotal?: number | null;
  readonly amount_total?: number | null;
  readonly payment_status?: string | null;
  readonly currency?: string | null;
}

interface SubscriptionInput {
  readonly id: string;
  readonly customer?: string | { readonly id: string } | null;
  readonly status: string;
  readonly metadata?: Record<string, string> | null;
  readonly trial_end?: number | null;
  readonly cancel_at?: number | null;
  readonly cancel_at_period_end: boolean;
  readonly schedule?: string | { readonly id: string } | null;
  readonly items: {
    readonly data: readonly {
      readonly price: {
        readonly id: string;
        readonly product?: string | { readonly id: string } | null;
      };
      readonly quantity?: number | null;
      readonly current_period_start?: number | null;
      readonly current_period_end?: number | null;
    }[];
  };
}

interface SubscriptionDeletedInput {
  readonly id: string;
  readonly metadata?: Record<string, string> | null;
  readonly items?: SubscriptionInput["items"];
}

interface SubscriptionPreviousAttributes {
  readonly trial_end?: number | null;
  readonly cancel_at?: number | null;
  readonly cancel_at_period_end?: boolean;
  readonly schedule?: string | { readonly id: string } | null;
}

interface SubscriptionScheduleInput {
  readonly id: string;
}

interface CheckoutSubscriptionContext {
  readonly customerId: string;
  readonly subscriptionId: string;
}

interface CheckoutCompletedOutcome {
  readonly marketingRewardEventId?: string;
  readonly drainOrgId: string | null;
  readonly orgIds: readonly string[];
}

interface InvoicePaidOrg {
  readonly orgId: string;
  readonly lastProcessedInvoiceId: string | null;
  readonly stripeSubscriptionId: string | null;
  readonly subscriptionStatus: string | null;
  readonly tier: string;
}

export interface SubscriptionInvoiceDetails {
  readonly subscription: SubscriptionInput;
  readonly tier: BillingSubscriptionTier;
  readonly priceId: string;
  readonly credits: number;
  readonly periodStartDate: Date | null;
  readonly periodEndDate: Date;
  readonly scheduledEndDate: Date | null;
  readonly expiresAt: Date;
}

interface PaidWebhookOutcome {
  readonly handled: boolean;
  readonly drainOrgId: string | null;
}

function subscriptionPeriodEnd(subscription: SubscriptionInput): Date | null {
  const periodEndUnix = knownBillingPlanPriceItem(
    subscription.items.data,
  )?.current_period_end;
  return typeof periodEndUnix === "number"
    ? new Date(periodEndUnix * 1000)
    : null;
}

function concurrencySubscriptionItem(subscription: SubscriptionInput):
  | {
      readonly price: { readonly id: string };
      readonly quantity?: number | null;
      readonly current_period_end?: number | null;
    }
  | undefined {
  return subscription.items.data.find((item) => {
    return isConcurrencyPriceId(item.price.id);
  });
}

function concurrencySubscriptionPeriodEnd(
  subscription: SubscriptionInput,
): Date | null {
  const periodEndUnix =
    concurrencySubscriptionItem(subscription)?.current_period_end;
  return typeof periodEndUnix === "number"
    ? new Date(periodEndUnix * 1000)
    : null;
}

function concurrencySubscriptionSlots(
  subscription: SubscriptionInput,
): number | null {
  const quantity = concurrencySubscriptionItem(subscription)?.quantity;
  return typeof quantity === "number" && quantity > 0 ? quantity : null;
}

interface ConcurrencySubscriptionState {
  readonly stripePriceId: string;
  readonly slots: number;
  readonly subscriptionStatus: string;
  readonly currentPeriodEnd: Date | null;
  readonly cancelAtPeriodEnd: boolean;
  readonly hasSchedule: boolean;
}

function concurrencySubscriptionState(
  subscription: SubscriptionInput,
): ConcurrencySubscriptionState | null {
  const item = concurrencySubscriptionItem(subscription);
  const slots = concurrencySubscriptionSlots(subscription);
  if (!item || !slots) {
    return null;
  }

  return {
    stripePriceId: item.price.id,
    slots,
    subscriptionStatus: subscription.status,
    currentPeriodEnd: concurrencySubscriptionPeriodEnd(subscription),
    hasSchedule:
      subscription.schedule !== null && subscription.schedule !== undefined,
    cancelAtPeriodEnd:
      subscription.cancel_at_period_end &&
      knownBillingPlanPriceItem(subscription.items.data) === undefined,
  };
}

async function retrieveConcurrencySubscriptionState(
  subscriptionId: string,
): Promise<ConcurrencySubscriptionState | null> {
  const result = await settle(
    getStripeClient().subscriptions.retrieve(subscriptionId),
  );
  if (!result.ok) {
    if (isStripeResourceMissingError(result.error)) {
      return null;
    }
    throw result.error;
  }
  return concurrencySubscriptionState(result.value);
}

function subscriptionCancelAt(subscription: SubscriptionInput): Date | null {
  return typeof subscription.cancel_at === "number"
    ? new Date(subscription.cancel_at * 1000)
    : null;
}

function subscriptionWillCancel(subscription: SubscriptionInput): boolean {
  return (
    subscription.cancel_at_period_end ||
    subscriptionCancelAt(subscription) !== null
  );
}

async function subscriptionScheduledEnd(
  stripe: ReturnType<typeof getStripeClient>,
  subscription: SubscriptionInput,
): Promise<Date | null> {
  return (
    subscriptionCancelAt(subscription) ??
    (await subscriptionScheduleCancellationEnd(stripe, subscription)) ??
    (subscription.cancel_at_period_end
      ? subscriptionPeriodEnd(subscription)
      : null)
  );
}

function customerIdFromSubscription(
  subscription: SubscriptionInput,
): string | null {
  return typeof subscription.customer === "string"
    ? subscription.customer
    : (subscription.customer?.id ?? null);
}

function subscriptionTrialEnd(subscription: SubscriptionInput): Date | null {
  return typeof subscription.trial_end === "number"
    ? new Date(subscription.trial_end * 1000)
    : null;
}

function subscriptionPendingChangeCleared(
  subscription: SubscriptionInput,
  previousAttributes: SubscriptionPreviousAttributes | undefined,
  willCancel: boolean,
): boolean {
  if (willCancel || subscriptionScheduleId(subscription)) {
    return false;
  }

  return (
    previousAttributes?.schedule !== undefined ||
    previousAttributes?.cancel_at !== undefined ||
    previousAttributes?.cancel_at_period_end === true
  );
}

function requiredSubscriptionTrialEnd(subscription: SubscriptionInput): Date {
  const trialEnd = subscriptionTrialEnd(subscription);
  if (!trialEnd) {
    throw new Error(
      `trialing subscription has no trial_end (subscriptionId=${subscription.id})`,
    );
  }
  return trialEnd;
}

function subscriptionCreditExpiresAt(
  subscription: SubscriptionInput,
  periodEndDate: Date,
): Date {
  const legacyExpiry = legacyDayGrantCreditExpiresAt(
    subscription.metadata ?? {},
    subscriptionCancelAt(subscription),
  );
  if (legacyExpiry) {
    return legacyExpiry;
  }

  if (subscription.status === "trialing") {
    return requiredSubscriptionTrialEnd(subscription);
  }

  const expiresAt = new Date(periodEndDate);
  expiresAt.setMonth(expiresAt.getMonth() + 1);
  return expiresAt;
}

const CREDITS_PER_DOLLAR = 1000;
function creditsFromAmountCents(
  amountCents: number | null | undefined,
): number {
  if (amountCents === undefined || amountCents === null) {
    return Number.NaN;
  }
  return Math.floor((amountCents * CREDITS_PER_DOLLAR) / 100);
}

function creditPurchaseAmount(session: CheckoutSessionInput): number {
  const metadata = session.metadata ?? {};
  if (metadata.creditsAmountMode === "amount_subtotal") {
    return creditsFromAmountCents(
      session.amount_subtotal ?? session.amount_total,
    );
  }
  if (metadata.creditsAmountMode === "amount_total") {
    return creditsFromAmountCents(session.amount_total);
  }
  return Number(metadata.creditsAmount);
}

function checkoutSessionInvoiceId(
  session: CheckoutSessionInput,
): string | null {
  if (typeof session.invoice === "string") {
    return session.invoice;
  }
  return session.invoice?.id ?? null;
}

function isArchivedBillingInvoice(invoice: InvoiceInput): boolean {
  return (
    isArchivedBillingMetadata(invoice.metadata) ||
    isArchivedBillingMetadata(invoice.parent?.subscription_details?.metadata)
  );
}

async function invoiceWithoutArchivedBillingLines(
  invoice: InvoiceInput,
  signal: AbortSignal,
): Promise<InvoiceInput | null> {
  const archivalHeader = isArchivedBillingInvoice(invoice);
  const lines = await survivingStripeBillingInvoiceLines(
    invoice.lines.data,
    [invoice.metadata, invoice.parent?.subscription_details?.metadata],
    getStripeClient(),
    signal,
  );
  // Do not allow invoice-level grant metadata to resurrect an excluded line.
  if ((archivalHeader || invoice.lines.data.length > 0) && lines.length === 0) {
    return null;
  }
  return {
    ...invoice,
    metadata: survivingInvoiceGrantMetadata(invoice, lines),
    lines: { ...invoice.lines, data: lines },
  };
}

function survivingInvoiceGrantMetadata(
  invoice: InvoiceInput,
  lines: readonly InvoiceLineInput[],
): Record<string, string> | null {
  if (
    !isArchivedBillingInvoice(invoice) &&
    lines.length === invoice.lines.data.length
  ) {
    return invoice.metadata;
  }
  const metadata = { ...invoice.metadata };
  // Header-only credit amounts/subtotals are not attributable to the surviving components.
  if (
    metadata.type === "auto_recharge" ||
    metadata.type === "credit_purchase"
  ) {
    delete metadata.type;
  }
  if (metadata.purpose === "credit_purchase") {
    delete metadata.purpose;
  }
  removeExcludedLegacyGrantMetadata(metadata, lines);
  return metadata;
}

function stripePreviewMetadataForEvent(
  event: StripeWebhookEvent,
): readonly (Readonly<Record<string, string>> | null | undefined)[] | null {
  switch (event.kind) {
    case "checkout.session.paid":
    case "checkout.session.failed": {
      return [event.object.metadata];
    }
    case "invoice.created":
    case "invoice.updated":
    case "invoice.finalized":
    case "invoice.deleted":
    case "invoice.voided":
    case "invoice.marked_uncollectible":
    case "invoice.paid": {
      return [
        event.object.metadata,
        event.object.parent?.subscription_details?.metadata,
      ];
    }
    case "customer.subscription.created":
    case "customer.subscription.updated":
    case "customer.subscription.deleted": {
      return [event.object.metadata];
    }
    default: {
      return null;
    }
  }
}

function shouldHandleStripeBillingEvent(event: StripeWebhookEvent): boolean {
  const metadataCandidates = stripePreviewMetadataForEvent(event);
  if (metadataCandidates === null) {
    return true;
  }
  if (
    event.kind === "invoice.deleted" &&
    !event.object.metadata &&
    !event.object.parent
  ) {
    // An ID-only deletion has no preview tag. The offer handler can only
    // withdraw an invoice ID already recorded in this preview.
    return true;
  }
  // Archival identity is isolated by billing component, not by whole event.
  return metadataCandidates.some((metadata) => {
    return isCurrentStripePreviewMetadata(metadata);
  });
}

function stripeObjectId(value: unknown): string | null {
  if (typeof value === "string") {
    return value;
  }
  if (typeof value !== "object" || value === null || !("id" in value)) {
    return null;
  }
  return typeof value.id === "string" ? value.id : null;
}

async function paymentIntentMatchesCurrentStripePreview(
  stripe: ReturnType<typeof getStripeClient>,
  paymentIntent: StripePaymentIntent,
  customerId: string,
): Promise<boolean> {
  if (isCurrentStripePreviewMetadata(paymentIntent.metadata)) {
    return true;
  }

  const customer = await stripe.customers.retrieve(customerId);
  if ("deleted" in customer && customer.deleted) {
    return false;
  }
  return isCurrentStripePreviewMetadata(customer.metadata);
}

async function handlePaymentIntentSucceeded(
  paymentIntent: StripePaymentIntent,
): Promise<void> {
  const customerId = stripeObjectId(paymentIntent.customer);
  const paymentMethodId = stripeObjectId(paymentIntent.payment_method);
  if (!customerId || !paymentMethodId) {
    return;
  }

  const stripe = getStripeClient();
  if (
    !(await paymentIntentMatchesCurrentStripePreview(
      stripe,
      paymentIntent,
      customerId,
    ))
  ) {
    return;
  }

  const paymentMethod = await stripe.paymentMethods.retrieve(paymentMethodId);
  if (
    paymentMethod.type !== "card" ||
    stripeObjectId(paymentMethod.customer) !== customerId
  ) {
    return;
  }

  await stripe.customers.update(customerId, {
    invoice_settings: { default_payment_method: paymentMethodId },
  });
}

function addBillingChangedOrgIds(
  target: Set<string>,
  orgIds: Iterable<string>,
): void {
  for (const orgId of orgIds) {
    target.add(orgId);
  }
}

const handleAutoRechargeInvoicePaid$ = command(
  async (
    { set },
    invoice: Pick<InvoiceInput, "id" | "metadata">,
    signal: AbortSignal,
  ): Promise<PaidWebhookOutcome> => {
    const metadata = invoice.metadata;
    if (!metadata || metadata.type !== "auto_recharge") {
      return { handled: false, drainOrgId: null };
    }

    const orgId = metadata.orgId;
    const creditsAmount = Number(metadata.creditsAmount);
    if (!orgId || !creditsAmount || Number.isNaN(creditsAmount)) {
      L.warn("Auto-recharge invoice has invalid metadata", {
        invoiceId: invoice.id,
        metadata,
      });
      return { handled: false, drainOrgId: null };
    }

    await set(
      grantPurchasedOrgCredits$,
      {
        orgId,
        source: "auto_recharge",
        stripeInvoiceId: invoice.id,
        amount: creditsAmount,
        expiresAt: autoRechargeNeverExpiresAt(),
        clearAutoRechargePending: true,
      },
      signal,
    );
    return { handled: true, drainOrgId: orgId };
  },
);

const handleCreditPurchaseInvoicePaid$ = command(
  async (
    { set },
    invoice: InvoiceInput,
    signal: AbortSignal,
  ): Promise<PaidWebhookOutcome> => {
    const metadata = invoice.metadata;
    if (
      !metadata ||
      (metadata.type !== "credit_purchase" &&
        metadata.purpose !== "credit_purchase")
    ) {
      return { handled: false, drainOrgId: null };
    }

    const historicalCheckout =
      metadata.purpose === "credit_purchase" &&
      metadata.creditsAmountMode === "amount_subtotal" &&
      Number(metadata.requestedCreditsAmount) > 0;
    if (
      metadata.userId ||
      metadata.taskKey ||
      (!historicalCheckout &&
        invoice.lines.data.some((line) => {
          return invoiceLinePriceId(line);
        }))
    ) {
      return { handled: true, drainOrgId: null };
    }
    const orgId = metadata.orgId;
    const creditsAmount = creditsFromAmountCents(invoice.subtotal);
    if (!orgId || !creditsAmount || Number.isNaN(creditsAmount)) {
      L.warn("credit_purchase invoice has invalid metadata or subtotal", {
        invoiceId: invoice.id,
        hasOrgId: Boolean(orgId),
        subtotal: invoice.subtotal ?? null,
        metadata,
      });
      return { handled: true, drainOrgId: null };
    }

    const expiresAt = creditPurchaseExpiresAt(metadata);
    if (!expiresAt) {
      L.warn(
        "credit_purchase invoice has invalid credits expiration metadata",
        {
          invoiceId: invoice.id,
          orgId,
          creditsExpiresAt:
            metadata[CREDIT_PURCHASE_EXPIRES_AT_METADATA_KEY] ?? null,
        },
      );
      return { handled: true, drainOrgId: null };
    }

    await set(
      grantPurchasedOrgCredits$,
      {
        orgId,
        source: "credit_purchase",
        stripeInvoiceId: invoice.id,
        amount: creditsAmount,
        expiresAt,
      },
      signal,
    );

    return { handled: true, drainOrgId: orgId };
  },
);

const grantInvoiceMemberCredits$ = command(
  async (
    { set },
    args: {
      readonly invoiceId: string;
      readonly details: MemberGrantInvoiceDetails;
      readonly legacy: boolean;
      readonly paidCents: number;
      readonly lineId?: string;
      readonly taskPayment?: TaskInvoicePayment | undefined;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    const { invoiceId, details } = args;
    const bound = await set(bindStripeCustomerFromMetadata$, {
      customerId: details.customerId,
      expectedOrgId: details.orgId,
      invoiceId,
    });
    signal.throwIfAborted();
    if (!bound) {
      throw new Error(
        "Member credit invoice customer does not belong to the invoice workspace",
      );
    }
    const purchased = !args.legacy && args.paidCents > 0;
    const grant: InvoiceUsagePackCreditGrant = {
      orgId: details.orgId,
      userId: details.userId,
      grantType: purchased ? "purchased" : "bonus",
      idempotencyKey: args.legacy
        ? legacyMemberInvoiceId(invoiceId, details.userId, false)
        : `invoice:${invoiceId}`,
      ...(purchased
        ? {
            refund: {
              invoiceId,
              invoiceLineId: args.lineId ?? null,
              amountCents: args.paidCents,
            },
          }
        : {}),
      amount: details.credits,
      expiresAt: details.creditsExpiresAt,
    };
    if (!args.taskPayment) {
      const { rowCount } = await db.execute(
        invoiceUsagePackCreditGrantSql({
          ...grant,
          expectedCustomerId: details.customerId,
        }),
      );
      signal.throwIfAborted();
      if (rowCount !== 1) {
        throw new Error("Member credit invoice identity or customer changed");
      }
      return;
    }
    // eslint-disable-next-line api/no-db-transaction -- Billing atomicity: the task receipt, credits and optional refund source must commit together; single-statement alternative: task reward deduplication needs a fresh snapshot after the wallet lock.
    await db.transaction(async (tx) => {
      const [wallet] = await tx
        .select({ customerId: orgMetadata.stripeCustomerId })
        .from(orgMetadata)
        .where(eq(orgMetadata.orgId, details.orgId))
        .for("update");
      if (wallet?.customerId !== details.customerId) {
        throw new Error("Member credit invoice customer changed");
      }
      const payment = args.taskPayment;
      if (payment) {
        if ((await tx.execute(priorTaskReward(payment))).rowCount) {
          return;
        }
      }
      const { rowCount } = await tx.execute(
        invoiceUsagePackCreditGrantSql(grant),
      );
      if (rowCount !== 1) {
        throw new Error("Member credit invoice identity changed");
      }
      if (payment) {
        await tx
          .insert(getStartedTaskPayments)
          .values(payment.receipt)
          .onConflictDoNothing({ target: getStartedTaskPayments.invoiceId });
      }
      signal.throwIfAborted();
    });
    signal.throwIfAborted();
  },
);

function planInvoiceMetadata(
  invoice: InvoiceInput,
  details: PlanGrantInvoiceDetails,
) {
  return {
    tier: details.tier,
    ...(details.customerId ? { stripeCustomerId: details.customerId } : {}),
    stripeSubscriptionId: null,
    subscriptionStatus: details.legacy ? "atom_grant" : "invoice_grant",
    cancelAtPeriodEnd: details.grantExpiresAt !== null,
    onboardingPaymentPending: false,
    lastProcessedInvoiceId: invoice.id,
    currentPeriodEnd: details.grantExpiresAt,
    pendingSubscriptionScheduleId: null,
    pendingSubscriptionTargetTier: details.grantExpiresAt
      ? CANCELED_SUBSCRIPTION_TARGET_TIER
      : null,
    pendingSubscriptionChangeAt: details.grantExpiresAt,
    updatedAt: nowDate(),
  };
}

function planInvoiceEntitlementValues(
  invoice: InvoiceInput,
  details: PlanGrantInvoiceDetails,
) {
  const grantLine = legacyGrantInvoiceLine(invoice) ?? invoice.lines.data[0];
  const periodStart = grantLine?.period.start;
  const sourceMetadata = retireMarketingMetadata({
    ...invoice.metadata,
    ...(details.legacy
      ? { [historicalPlanInvoiceField]: invoice.id }
      : { invoiceId: invoice.id }),
  });
  return {
    ...orgPlanEntitlementValues(
      {
        orgId: details.orgId,
        tier: details.tier,
        source: details.legacy ? historicalPlanSource : "stripe_invoice_grant",
        currentPeriodStart:
          typeof periodStart === "number" ? new Date(periodStart * 1000) : null,
        currentPeriodEnd: details.grantExpiresAt,
        expiresAt: details.grantExpiresAt,
        stripePriceId: grantLine ? invoiceLinePriceId(grantLine) : null,
        showUsagePack:
          invoice.metadata?.planVersion === "usagePack" ||
          Boolean(invoice.metadata?.planExpiresAt),
        sourceMetadata,
      },
      { stripeSubscriptionId: null, sourceMetadata },
    ),
    stripeProductId: null,
    metadataHash: null,
  };
}

function bundledOrgCreditGrantSql(
  invoiceId: string,
  details: PlanGrantInvoiceDetails,
) {
  return orgCreditInvoiceGrantSql(
    details.orgId,
    {
      source: "subscription_renewal",
      stripeInvoiceId: invoiceId,
      amount: details.credits,
      expiresAt: details.creditExpiresAt,
    },
    nowDate(),
  );
}

function bundledMemberCreditGrantSql(
  invoiceId: string,
  orgId: string,
  member: BundledMemberCredits,
) {
  return invoiceUsagePackCreditGrantSql({
    orgId,
    userId: member.userId,
    grantType: "bonus",
    idempotencyKey: legacyMemberInvoiceId(invoiceId, member.userId, true),
    amount: member.credits,
    expiresAt: member.expiresAt,
  });
}

type BillingTransaction = Parameters<Parameters<Db["transaction"]>[0]>[0];
async function lockPlanGrantWallet(
  tx: BillingTransaction,
  details: PlanGrantInvoiceDetails,
) {
  const [inserted] = await tx
    .insert(orgMetadataCanonicalWrites)
    .values({
      orgId: details.orgId,
      ...(details.customerId ? { stripeCustomerId: details.customerId } : {}),
    })
    .onConflictDoNothing({ target: orgMetadataCanonicalWrites.orgId })
    .returning({ tier: orgMetadata.tier });
  const insertedTier = orgTierSchema.safeParse(inserted?.tier);
  if (insertedTier.success) {
    await tx
      .insert(orgPlanEntitlements)
      .values(
        orgPlanEntitlementValues(
          {
            orgId: details.orgId,
            tier: insertedTier.data,
            source: "org_metadata_migration",
          },
          { stripeSubscriptionId: null, sourceMetadata: {} },
        ),
      )
      .onConflictDoNothing({ target: orgPlanEntitlements.orgId });
  }
  const [wallet] = await tx
    .select({
      tier: orgMetadata.tier,
      orgCustomerId: orgMetadata.stripeCustomerId,
      subscriptionId: orgMetadata.stripeSubscriptionId,
      lastInvoiceId: orgMetadata.lastProcessedInvoiceId,
      planKey: orgPlanEntitlements.planKey,
      status: orgPlanEntitlements.status,
      planSubscriptionId: orgPlanEntitlements.stripeSubscriptionId,
    })
    .from(orgMetadata)
    .leftJoin(
      orgPlanEntitlements,
      eq(orgPlanEntitlements.orgId, orgMetadata.orgId),
    )
    .where(eq(orgMetadata.orgId, details.orgId))
    .for("update", { of: orgMetadata });
  return wallet;
}

async function historicalPlanAlreadySettled(
  tx: BillingTransaction,
  invoiceId: string,
  details: PlanGrantInvoiceDetails,
) {
  if (!details.legacy) {
    return false;
  }
  const [reference] = await tx
    .select({ id: billingLegacyPlanInvoiceReferences.invoiceId })
    .from(billingLegacyPlanInvoiceReferences)
    .where(
      and(
        eq(billingLegacyPlanInvoiceReferences.orgId, details.orgId),
        eq(billingLegacyPlanInvoiceReferences.source, historicalPlanSource),
        eq(
          billingLegacyPlanInvoiceReferences.metadataKey,
          historicalPlanInvoiceField,
        ),
        eq(billingLegacyPlanInvoiceReferences.invoiceId, invoiceId),
      ),
    );
  if (reference) {
    return true;
  }
  // An older worker may still have settled a bundle after the migration.
  const priorBundle = details.memberUsagePack
    ? await tx
        .select({ id: usagePackCreditGrants.id })
        .from(usagePackCreditGrants)
        .where(
          eq(
            usagePackCreditGrants.idempotencyKey,
            legacyMemberInvoiceId(
              invoiceId,
              details.memberUsagePack.userId,
              true,
            ),
          ),
        )
        .limit(1)
    : [];
  return priorBundle.length > 0;
}

const publishPlanGrantInvoice$ = command(
  async (
    { set },
    input: {
      readonly invoice: InvoiceInput;
      readonly details: PlanGrantInvoiceDetails;
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const { invoice, details } = input;
    const [org] = await db
      .select({ customerId: orgMetadata.stripeCustomerId })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, details.orgId));
    signal.throwIfAborted();
    if (
      details.customerId &&
      org?.customerId &&
      details.customerId !== org.customerId
    ) {
      return false;
    }
    const customerId = details.customerId ?? org?.customerId;
    const subscriptions = customerId
      ? await listAllStripeSubscriptions(getStripeClient(), {
          customer: customerId,
          status: "all",
        })
      : [];
    const hasMainPlan = subscriptions.some((subscription) => {
      if (isLiveMainSubscription(subscription)) {
        return true;
      }
      // A historical plan-only gift may lack a wallet lot. A newer purchased
      // subscription must still supersede that gift after it has been canceled.
      return Boolean(
        details.legacy &&
        invoice.created &&
        subscription.status === "canceled" &&
        (subscription.created ?? 0) >= invoice.created &&
        tierFromSubscription(subscription),
      );
    });
    if (details.credits > 0) {
      await set(expireOrgCredits$, details.orgId, signal);
    }
    signal.throwIfAborted();
    // eslint-disable-next-line api/no-db-transaction -- Billing atomicity: plan invoice receipts, shared/member credit grants and plan publication must commit or roll back together; single-statement alternative: wallet arbitration precedes a fresh expiration check, and a later rejected member grant must roll back earlier financial writes.
    return await db.transaction(async (tx) => {
      const wallet = await lockPlanGrantWallet(tx, details);
      if (
        !wallet ||
        (wallet.orgCustomerId && wallet.orgCustomerId !== customerId)
      ) {
        return false;
      }
      const alreadySettled = await historicalPlanAlreadySettled(
        tx,
        invoice.id,
        details,
      );
      const eligible =
        !alreadySettled &&
        !hasMainPlan &&
        wallet.tier === "limited-free-1" &&
        (!wallet.planKey || wallet.planKey === "limited-free-1") &&
        wallet.status !== "suspended" &&
        !wallet.subscriptionId &&
        !wallet.planSubscriptionId &&
        wallet.lastInvoiceId !== invoice.id;
      const [receipt] = await tx
        .insert(billingPlanGrantReceipts)
        .values({
          invoiceId: invoice.id,
          orgId: details.orgId,
          applied: eligible || alreadySettled,
        })
        .onConflictDoNothing()
        .returning({ id: billingPlanGrantReceipts.invoiceId });
      if (!eligible || !receipt) {
        return false;
      }
      if (details.credits > 0) {
        const [pending] = await tx
          .select()
          .from(pendingOrgCreditExpirationQuery(details.orgId, nowDate()));
        requireNoPendingOrgCreditExpiration(details.orgId, pending);
        const count = (
          await tx.execute(bundledOrgCreditGrantSql(invoice.id, details))
        ).rowCount;
        if (count !== 1) {
          return false;
        }
      }
      await tx
        .update(orgMetadata)
        .set(planInvoiceMetadata(invoice, details))
        .where(eq(orgMetadata.orgId, details.orgId));
      const values = planInvoiceEntitlementValues(invoice, details);
      await tx
        .insert(orgPlanEntitlements)
        .values(values)
        .onConflictDoUpdate({ target: orgPlanEntitlements.orgId, set: values });
      if (details.memberUsagePack) {
        const count = (
          await tx.execute(
            bundledMemberCreditGrantSql(
              invoice.id,
              details.orgId,
              details.memberUsagePack,
            ),
          )
        ).rowCount;
        if (count !== 1) {
          throw new Error("Bundled member credit invoice identity changed");
        }
      }
      signal.throwIfAborted();
      return true;
    });
  },
);

/** A verified paid invoice posts the task receipt in the same transaction as its credits. */
function taskInvoicePayment(
  invoice: InvoiceInput,
  details: OrgGrantInvoiceDetails | MemberGrantInvoiceDetails,
): TaskInvoicePayment | undefined {
  const metadata = invoice.metadata;
  if (!metadata) {
    return undefined;
  }
  const identity = taskInvoiceIdentity(metadata);
  const historical =
    !identity && isLegacyGrantInvoice(invoice)
      ? legacyTaskInvoiceMetadata(metadata)
      : undefined;
  const task = identity ?? historical;
  if (!task) {
    return undefined;
  }
  const userId = details.kind === "credits" ? null : details.userId;
  const completion = taskCompletionIdentity(
    details.orgId,
    userId,
    task.questKey,
    historical?.rewardKey ??
      metadata.taskCompletionKey ??
      metadata.taskInstance ??
      null,
  );
  return {
    completion,
    receipt: {
      // Older receipts keep their original claim or invoice identity. Advance
      // receipts reserve the completion ID while rewardKey still names the offer.
      id:
        historical?.id ??
        (metadata.taskCompletionKey ? completion.id : crypto.randomUUID()),
      invoiceId: invoice.id,
      rewardKey: task.rewardKey,
      sourceEventId: metadata.taskSourceEventId
        ? uuid().parse(metadata.taskSourceEventId)
        : null,
      questKey: task.questKey,
      orgId: details.orgId,
      beneficiaryUserId: userId,
      credits: details.credits,
      grantedAt: invoice.status_transitions?.paid_at
        ? new Date(invoice.status_transitions.paid_at * 1000)
        : nowDate(),
      expiresAt:
        details.kind === "credits"
          ? details.creditExpiresAt
          : details.creditsExpiresAt,
    },
  };
}

const invoiceCustomerMatches$ = command(
  async (
    { set },
    args: { orgId: string; customerId: string; invoiceId: string },
  ) => {
    const [binding] = await set(writeDb$)
      .select({ id: orgMetadata.stripeCustomerId })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, args.orgId));
    if (binding?.id) {
      return binding.id === args.customerId;
    }
    // A new workspace can receive its first invoice before App has ever opened Checkout.
    return set(bindStripeCustomerFromMetadata$, {
      customerId: args.customerId,
      expectedOrgId: args.orgId,
      invoiceId: args.invoiceId,
    });
  },
);

/** Stripe event times have one-second resolution. Read the current draft so a delayed update cannot restore an older line. */
async function currentTaskOfferInvoice(invoiceId: string) {
  const result = await settle(getStripeClient().invoices.retrieve(invoiceId));
  if (result.ok) {
    return result.value;
  }
  if (isStripeResourceMissingError(result.error)) {
    return null;
  }
  throw result.error;
}

const withdrawStoredTaskInvoice$ = command(
  async ({ set }, invoiceId: string, signal: AbortSignal) => {
    const [previous] = await set(writeDb$)
      .update(billingTaskInvoiceOffers)
      .set({ withdrawn: true, credits: 0, updatedAt: nowDate() })
      .where(
        and(
          eq(billingTaskInvoiceOffers.invoiceId, invoiceId),
          eq(billingTaskInvoiceOffers.withdrawn, false),
        ),
      )
      .returning({
        orgId: billingTaskInvoiceOffers.orgId,
        userId: billingTaskInvoiceOffers.userId,
      });
    signal.throwIfAborted();
    if (previous) {
      await notifyInvoiceRewardChanged(previous.orgId, previous.userId);
    }
  },
);

type InvoiceWebhook = Extract<StripeWebhookEvent, { object: StripeInvoice }>;
const reconcileUnscopedTaskInvoice$ = command(
  async (
    { set },
    event: InvoiceWebhook,
    terminal: boolean,
    signal: AbortSignal,
  ) => {
    // A deletion can contain only the invoice ID. A late creation re-reads Stripe and finds it gone.
    if (terminal) {
      await set(withdrawStoredTaskInvoice$, event.object.id, signal);
    } else if (event.kind === "invoice.updated") {
      const [prior] = await set(writeDb$)
        .select({ key: billingTaskInvoiceOffers.rewardKey })
        .from(billingTaskInvoiceOffers)
        .where(
          and(
            eq(billingTaskInvoiceOffers.invoiceId, event.object.id),
            eq(billingTaskInvoiceOffers.withdrawn, false),
          ),
        );
      signal.throwIfAborted();
      if (prior) {
        const current = await currentTaskOfferInvoice(event.object.id);
        signal.throwIfAborted();
        if (
          !current ||
          taskInvoiceIdentity(current.metadata)?.rewardKey !== prior.key
        ) {
          await set(withdrawStoredTaskInvoice$, event.object.id, signal);
        }
      }
    }
  },
);
function invoiceOfferValues(
  current: StripeInvoice | null,
  customerId: string,
  rewardKey: string,
) {
  const withdrawn =
    !current ||
    (current.status !== "draft" && current.status !== "open") ||
    customerIdFromInvoice(current) !== customerId ||
    taskInvoiceIdentity(current.metadata)?.rewardKey !== rewardKey;
  const details =
    current && !withdrawn ? registeredInvoiceGrant(current) : null;
  if (!details || details.kind === "plan") {
    return { withdrawn, credits: 0, expiresAt: null };
  }
  return {
    withdrawn,
    credits: details.credits,
    expiresAt:
      details.kind === "credits"
        ? details.creditExpiresAt
        : details.creditsExpiresAt,
  };
}

const projectTaskInvoiceOffer$ = command(
  async (
    { set },
    event: Extract<StripeWebhookEvent, { object: StripeInvoice }>,
    signal: AbortSignal,
  ) => {
    const snapshot = event.object;
    const identity = taskInvoiceIdentity(snapshot.metadata);
    const terminal =
      event.kind === "invoice.deleted" ||
      event.kind === "invoice.voided" ||
      event.kind === "invoice.marked_uncollectible";
    if (!identity || !snapshot.metadata) {
      await set(reconcileUnscopedTaskInvoice$, event, terminal, signal);
      return;
    }
    const orgId = snapshot.metadata.orgId;
    const customerId = customerIdFromInvoice(snapshot);
    if (!orgId || !customerId || subscriptionIdFromInvoice(snapshot)) {
      return;
    }
    const checkedAt = nowDate();
    if (
      !(await set(invoiceCustomerMatches$, {
        invoiceId: snapshot.id,
        orgId,
        customerId,
      }))
    ) {
      return;
    }
    signal.throwIfAborted();
    const userId = snapshot.metadata.userId ?? null;
    const offer = {
      invoiceId: snapshot.id,
      orgId,
      userId,
      ...identity,
      createdAt: new Date((snapshot.created ?? event.created) * 1000),
      updatedAt: checkedAt,
    };
    const db = set(writeDb$);
    if (!terminal) {
      // An ID-only deletion must be able to withdraw the first draft while Stripe's read is in flight.
      await db
        .insert(billingTaskInvoiceOffers)
        .values({ ...offer, credits: 0, withdrawn: false })
        .onConflictDoNothing({ target: billingTaskInvoiceOffers.invoiceId });
      signal.throwIfAborted();
    }
    const current = terminal
      ? null
      : await currentTaskOfferInvoice(snapshot.id);
    signal.throwIfAborted();
    // The paid event commits the wallet and task receipt together.
    if (current?.status === "paid") {
      return;
    }
    const values = invoiceOfferValues(current, customerId, identity.rewardKey);
    const { withdrawn, credits, expiresAt } = values;
    const sameScope = eq(
      billingTaskInvoiceOffers.rewardKey,
      identity.rewardKey,
    );
    const [changed] = await db
      .insert(billingTaskInvoiceOffers)
      .values({ ...offer, ...values })
      .onConflictDoUpdate({
        target: billingTaskInvoiceOffers.invoiceId,
        set: {
          credits: sql`CASE WHEN ${sameScope} THEN ${credits}::bigint ELSE 0 END`,
          withdrawn: sql`${withdrawn}::boolean OR NOT (${sameScope})`,
          updatedAt: checkedAt,
          expiresAt,
        },
        setWhere: and(
          eq(billingTaskInvoiceOffers.withdrawn, false),
          withdrawn
            ? sql`true`
            : sql`${billingTaskInvoiceOffers.updatedAt} <= ${checkedAt.toISOString()}::timestamp`,
        ),
      })
      .returning({
        orgId: billingTaskInvoiceOffers.orgId,
        userId: billingTaskInvoiceOffers.userId,
      });
    signal.throwIfAborted();
    if (changed) {
      await notifyInvoiceRewardChanged(changed.orgId, changed.userId);
    }
  },
);

const invoiceGrantRecipientMatches$ = command(
  async (
    { set },
    invoice: InvoiceInput,
    details: InvoiceGrantDetails,
    signal: AbortSignal,
  ) => {
    if (
      !details.customerId ||
      !(await set(invoiceCustomerMatches$, {
        invoiceId: invoice.id,
        orgId: details.orgId,
        customerId: details.customerId,
      }))
    ) {
      return false;
    }

    if (details.kind !== "plan") {
      const [offer] = await set(writeDb$)
        .select({ key: billingTaskInvoiceOffers.rewardKey })
        .from(billingTaskInvoiceOffers)
        .where(eq(billingTaskInvoiceOffers.invoiceId, invoice.id));
      signal.throwIfAborted();
      if (
        offer &&
        offer.key !== taskInvoiceIdentity(invoice.metadata)?.rewardKey
      ) {
        return false;
      }
    }

    return true;
  },
);

const settleCreditGrant$ = command(
  async (
    { set },
    invoice: InvoiceInput,
    details: OrgGrantInvoiceDetails | MemberGrantInvoiceDetails,
    legacy: boolean,
    signal: AbortSignal,
  ): Promise<PaidWebhookOutcome> => {
    if (details.kind === "credits") {
      if (legacyWorkspaceCreditInvoice(invoice.metadata)) {
        if (
          !details.customerId ||
          !(await set(bindStripeCustomerFromMetadata$, {
            customerId: details.customerId,
            expectedOrgId: details.orgId,
            invoiceId: invoice.id,
          }))
        ) {
          throw new Error(
            "Workspace reward customer does not match the invoice",
          );
        }
      }
      await set(
        grantPurchasedOrgCredits$,
        {
          orgId: details.orgId,
          source: invoice.metadata?.taskKey
            ? "invoice_task_reward"
            : legacyWorkspaceCreditInvoice(invoice.metadata)
              ? "get_started_reward"
              : "credit_purchase",
          taskPayment: taskInvoicePayment(invoice, details),
          expectedCustomerId: !legacy
            ? (details.customerId ?? undefined)
            : undefined,
          stripeInvoiceId: invoice.id,
          amount: details.credits,
          expiresAt: details.creditExpiresAt,
        },
        signal,
      );
    } else {
      await set(
        grantInvoiceMemberCredits$,
        {
          invoiceId: invoice.id,
          legacy,
          paidCents: invoice.amount_paid,
          lineId: invoice.lines.data[0]?.id,
          details,
          taskPayment: taskInvoicePayment(invoice, details),
        },
        signal,
      );
    }
    signal.throwIfAborted();
    if (invoice.metadata?.taskKey) {
      const offer = taskInvoiceIdentity(invoice.metadata);
      if (offer && invoice.metadata.taskCompletionKey) {
        // The completion may already have a legacy receipt under another invoice.
        // Keep the paid offer closed even if its first draft event arrives later.
        const at = nowDate();
        await set(writeDb$)
          .insert(billingTaskInvoiceOffers)
          .values({
            ...offer,
            invoiceId: invoice.id,
            orgId: details.orgId,
            userId: invoice.metadata.userId ?? null,
            credits: 0,
            withdrawn: true,
            updatedAt: at,
            createdAt: invoice.created ? new Date(invoice.created * 1000) : at,
          })
          .onConflictDoUpdate({
            target: billingTaskInvoiceOffers.invoiceId,
            set: { credits: 0, withdrawn: true, updatedAt: at },
            setWhere: eq(billingTaskInvoiceOffers.withdrawn, false),
          });
      }
      await notifyInvoiceRewardChanged(
        details.orgId,
        invoice.metadata.userId ?? null,
      );
    }
    L.debug("credit invoice processed", {
      invoiceId: invoice.id,
      orgId: details.orgId,
      kind: details.kind,
      credits: details.credits,
    });
    return { handled: true, drainOrgId: details.orgId };
  },
);

const handleInvoiceGrantPaid$ = command(
  async (
    { set },
    invoice: InvoiceInput,
    signal: AbortSignal,
  ): Promise<PaidWebhookOutcome> => {
    const legacy = isLegacyGrantInvoice(invoice);
    const registered =
      !subscriptionIdFromInvoice(invoice) &&
      invoice.lines.data.some((line) => {
        return invoiceGrantPrice(invoiceLinePriceId(line));
      });
    if (!legacy && !registered) {
      return { handled: false, drainOrgId: null };
    }

    const details = legacy
      ? readLegacyInvoiceGrant(invoice)
      : registeredInvoiceGrant(invoice);
    if (!details) {
      return { handled: true, drainOrgId: null };
    }

    if (
      !legacy &&
      !(await set(invoiceGrantRecipientMatches$, invoice, details, signal))
    ) {
      return { handled: true, drainOrgId: null };
    }

    if (details.kind !== "plan") {
      return await set(settleCreditGrant$, invoice, details, legacy, signal);
    }
    const applied = await set(
      publishPlanGrantInvoice$,
      { invoice, details },
      signal,
    );
    if (!applied) {
      return { handled: true, drainOrgId: null };
    }

    L.debug("plan grant invoice processed", {
      invoiceId: invoice.id,
      orgId: details.orgId,
      tier: details.tier,
      grantExpiresAt: details.grantExpiresAt?.toISOString() ?? null,
      creditExpiresAt: details.creditExpiresAt.toISOString(),
      memberUsagePackCredits: details.memberUsagePack?.credits ?? 0,
      memberUsagePackUserId: details.memberUsagePack?.userId ?? null,
    });
    return { handled: true, drainOrgId: details.orgId };
  },
);

const handleCreditPurchaseCompleted$ = command(
  async (
    { set },
    session: CheckoutSessionInput,
    signal: AbortSignal,
  ): Promise<string | null> => {
    if (session.payment_status !== "paid") {
      L.debug("credit_purchase checkout completed before payment settled", {
        sessionId: session.id,
        paymentStatus: session.payment_status ?? null,
      });
      return null;
    }

    const metadata = session.metadata ?? {};
    const orgId = metadata.orgId;
    const creditsAmount = creditPurchaseAmount(session);

    if (!orgId || !creditsAmount || Number.isNaN(creditsAmount)) {
      L.warn("credit_purchase checkout has invalid metadata or amount", {
        sessionId: session.id,
        hasOrgId: Boolean(orgId),
        amountSubtotal: session.amount_subtotal ?? null,
        amountTotal: session.amount_total ?? null,
        metadata,
      });
      return null;
    }

    const expiresAt = creditPurchaseExpiresAt(metadata);
    if (!expiresAt) {
      L.warn(
        "credit_purchase checkout has invalid credits expiration metadata",
        {
          sessionId: session.id,
          orgId,
          creditsExpiresAt:
            metadata[CREDIT_PURCHASE_EXPIRES_AT_METADATA_KEY] ?? null,
        },
      );
      return null;
    }

    await set(
      grantPurchasedOrgCredits$,
      {
        orgId,
        source: "credit_purchase",
        stripeInvoiceId: session.id,
        amount: creditsAmount,
        expiresAt,
      },
      signal,
    );

    return orgId;
  },
);

function checkoutSubscriptionContext(
  session: CheckoutSessionInput,
): CheckoutSubscriptionContext | null {
  const subscriptionId =
    typeof session.subscription === "string"
      ? session.subscription
      : session.subscription?.id;
  if (!subscriptionId) {
    L.warn("checkout.session.completed without subscription ID", {
      sessionId: session.id,
    });
    return null;
  }

  const customerId =
    typeof session.customer === "string"
      ? session.customer
      : session.customer?.id;
  if (!customerId) {
    L.warn("checkout.session.completed without customer ID", {
      sessionId: session.id,
    });
    return null;
  }

  return { customerId, subscriptionId };
}

function checkoutCustomerId(session: CheckoutSessionInput): string | null {
  return typeof session.customer === "string"
    ? session.customer
    : (session.customer?.id ?? null);
}

function setupIntentPaymentMethodId(value: unknown): string | null {
  if (typeof value !== "object" || value === null) {
    return null;
  }
  const setupIntent = value as {
    readonly payment_method?: string | { readonly id: string } | null;
  };
  const paymentMethod = setupIntent.payment_method;
  if (typeof paymentMethod === "string") {
    return paymentMethod;
  }
  return paymentMethod?.id ?? null;
}

async function checkoutSetupPaymentMethodId(
  stripe: ReturnType<typeof getStripeClient>,
  session: CheckoutSessionInput,
): Promise<string | null> {
  const directPaymentMethodId = setupIntentPaymentMethodId(
    session.setup_intent,
  );
  if (directPaymentMethodId) {
    return directPaymentMethodId;
  }

  const refreshed = await stripe.checkout.sessions.retrieve(session.id, {
    expand: ["setup_intent"],
  });
  return setupIntentPaymentMethodId(
    (refreshed as { readonly setup_intent?: unknown }).setup_intent,
  );
}

function billingRestoreCheckoutMetadata(
  session: CheckoutSessionInput,
): { readonly orgId: string; readonly subscriptionId: string } | null {
  if (session.metadata?.purpose !== BILLING_RESTORE_PURPOSE) {
    return null;
  }

  const orgId = session.metadata.orgId;
  const subscriptionId = session.metadata.subscriptionId;
  if (!orgId || !subscriptionId) {
    L.warn("billing restore checkout missing metadata", {
      sessionId: session.id,
      orgId: orgId ?? null,
      subscriptionId: subscriptionId ?? null,
    });
    return null;
  }
  return { orgId, subscriptionId };
}

function billingPurchaseCheckoutMetadata(
  session: CheckoutSessionInput,
): { readonly orgId: string; readonly subscriptionId: string } | null {
  if (session.metadata?.purpose !== BILLING_PURCHASE_PURPOSE) {
    return null;
  }
  const orgId = session.metadata.orgId;
  const subscriptionId = session.metadata.subscriptionId;
  if (!orgId || !subscriptionId) {
    L.warn("billing purchase checkout missing metadata", {
      sessionId: session.id,
      orgId: orgId ?? null,
      subscriptionId: subscriptionId ?? null,
    });
    return null;
  }
  return { orgId, subscriptionId };
}

function billingDowngradeTargetTier(
  value: string | undefined,
): BillingDowngradeCheckoutTargetTier | null {
  if (value === "pro") {
    return value;
  }
  if (value === "limited-free-1") {
    return value;
  }
  return null;
}

function billingDowngradeCheckoutMetadata(session: CheckoutSessionInput): {
  readonly orgId: string;
  readonly subscriptionId: string;
  readonly targetTier: BillingDowngradeCheckoutTargetTier;
} | null {
  if (session.metadata?.purpose !== BILLING_DOWNGRADE_PURPOSE) {
    return null;
  }

  const orgId = session.metadata.orgId;
  const subscriptionId = session.metadata.subscriptionId;
  const targetTier = billingDowngradeTargetTier(session.metadata.targetTier);
  if (!orgId || !subscriptionId || !targetTier) {
    L.warn("billing downgrade checkout missing metadata", {
      sessionId: session.id,
      orgId: orgId ?? null,
      subscriptionId: subscriptionId ?? null,
      targetTier: session.metadata.targetTier ?? null,
    });
    return null;
  }
  return { orgId, subscriptionId, targetTier };
}

const billingSetupSubscriptionState$ = command(
  async (
    { set },
    args: {
      readonly metadata: {
        readonly orgId: string;
        readonly subscriptionId: string;
      };
      readonly subscriptionScope: "plan" | "purchase";
    },
    signal: AbortSignal,
  ) => {
    const { metadata, subscriptionScope } = args;
    const db = set(writeDb$);
    const [org] = await db
      .select({
        stripeCustomerId: orgMetadata.stripeCustomerId,
        stripeSubscriptionId: orgMetadata.stripeSubscriptionId,
      })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, metadata.orgId))
      .limit(1);
    signal.throwIfAborted();
    let subscriptionMatches =
      org?.stripeSubscriptionId === metadata.subscriptionId;
    let expectedCustomerId = org?.stripeCustomerId ?? null;
    if (subscriptionScope === "purchase") {
      const [usagePackRows, concurrencyRows] = await Promise.all([
        db
          .select({ stripeCustomerId: usagePackSubscriptions.stripeCustomerId })
          .from(usagePackSubscriptions)
          .where(
            and(
              eq(usagePackSubscriptions.orgId, metadata.orgId),
              eq(
                usagePackSubscriptions.stripeSubscriptionId,
                metadata.subscriptionId,
              ),
            ),
          )
          .limit(1),
        db
          .select({
            stripeSubscriptionId:
              orgConcurrencySubscriptions.stripeSubscriptionId,
          })
          .from(orgConcurrencySubscriptions)
          .where(
            and(
              eq(orgConcurrencySubscriptions.orgId, metadata.orgId),
              eq(
                orgConcurrencySubscriptions.stripeSubscriptionId,
                metadata.subscriptionId,
              ),
            ),
          )
          .limit(1),
      ]);
      signal.throwIfAborted();
      subscriptionMatches ||=
        usagePackRows.length > 0 || concurrencyRows.length > 0;
      expectedCustomerId ??= usagePackRows[0]?.stripeCustomerId ?? null;
    }
    return { org, subscriptionMatches, expectedCustomerId };
  },
);

const applyBillingSetupPaymentMethod$ = command(
  async (
    { set },
    args: {
      readonly session: CheckoutSessionInput;
      readonly metadata: {
        readonly orgId: string;
        readonly subscriptionId: string;
      };
      readonly purpose: "restore" | "downgrade" | "purchase";
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const { session, metadata, purpose } = args;
    if (session.mode !== "setup") {
      L.warn(`billing ${purpose} checkout completed with unexpected mode`, {
        sessionId: session.id,
        mode: session.mode ?? null,
      });
      return false;
    }
    const customerId = checkoutCustomerId(session);
    if (!customerId) {
      L.warn(`billing ${purpose} checkout completed without customer`, {
        sessionId: session.id,
        orgId: metadata.orgId,
      });
      return false;
    }

    const { org, subscriptionMatches, expectedCustomerId } = await set(
      billingSetupSubscriptionState$,
      {
        metadata,
        subscriptionScope: purpose === "purchase" ? "purchase" : "plan",
      },
      signal,
    );
    if (
      !org ||
      !subscriptionMatches ||
      (expectedCustomerId !== null && expectedCustomerId !== customerId)
    ) {
      L.warn(
        `billing ${purpose} checkout no longer matches org billing state`,
        {
          sessionId: session.id,
          orgId: metadata.orgId,
          customerId,
          metadataSubscriptionId: metadata.subscriptionId,
          orgStripeCustomerId: org?.stripeCustomerId ?? null,
          orgStripeSubscriptionId: org?.stripeSubscriptionId ?? null,
          subscriptionScope: purpose === "purchase" ? "purchase" : "plan",
        },
      );
      return false;
    }
    const stripe = getStripeClient();
    const paymentMethodId = await checkoutSetupPaymentMethodId(stripe, session);
    signal.throwIfAborted();
    if (!paymentMethodId) {
      L.warn(`billing ${purpose} checkout has no setup payment method`, {
        sessionId: session.id,
        orgId: metadata.orgId,
      });
      return false;
    }
    await stripe.customers.update(customerId, {
      invoice_settings: { default_payment_method: paymentMethodId },
    });
    signal.throwIfAborted();
    return true;
  },
);

const handleBillingSetupCheckoutCompleted$ = command(
  async (
    { set },
    session: CheckoutSessionInput,
    signal: AbortSignal,
  ): Promise<CheckoutCompletedOutcome | null> => {
    const restore = billingRestoreCheckoutMetadata(session);
    const downgrade = billingDowngradeCheckoutMetadata(session);
    const purchase = billingPurchaseCheckoutMetadata(session);
    const metadata = restore ?? downgrade ?? purchase;
    if (!metadata) {
      return null;
    }
    const purpose = restore ? "restore" : downgrade ? "downgrade" : "purchase";
    const ignored = { drainOrgId: null, orgIds: [] };
    const paymentMethodSet = await set(
      applyBillingSetupPaymentMethod$,
      {
        session,
        metadata,
        purpose,
      },
      signal,
    );
    if (!paymentMethodSet) {
      return ignored;
    }
    if (restore) {
      const result = await set(
        restoreSubscription$,
        {
          orgId: restore.orgId,
          requirePaymentMethod: false,
        },
        signal,
      );
      if (!result.ok) {
        L.warn("billing restore checkout could not restore subscription", {
          sessionId: session.id,
          orgId: restore.orgId,
          reason: result.reason,
        });
        return ignored;
      }
    } else if (downgrade) {
      const result = await set(
        downgradeSubscription$,
        {
          orgId: downgrade.orgId,
          targetTier: downgrade.targetTier,
          requirePaymentMethod: false,
        },
        signal,
      );
      if (!result.ok) {
        L.warn("billing downgrade checkout could not downgrade subscription", {
          sessionId: session.id,
          orgId: downgrade.orgId,
          reason: result.reason,
        });
        return ignored;
      }
    }
    signal.throwIfAborted();
    return { drainOrgId: null, orgIds: [metadata.orgId] };
  },
);

const shouldSkipSubscriptionBinding$ = command(
  async (
    { get },
    args: {
      readonly customerId: string;
      readonly subscriptionId: string;
      readonly subscriptionStatus: string;
      readonly tier: BillingSubscriptionTier;
    },
  ): Promise<boolean> => {
    const db = get(db$);
    const [existing] = await db
      .select({
        stripeSubscriptionId: orgMetadata.stripeSubscriptionId,
        subscriptionStatus: orgMetadata.subscriptionStatus,
        tier: orgMetadata.tier,
      })
      .from(orgMetadata)
      .where(eq(orgMetadata.stripeCustomerId, args.customerId))
      .limit(1);

    if (existing?.stripeSubscriptionId === args.subscriptionId) {
      L.debug("subscription binding already processed", {
        subscriptionId: args.subscriptionId,
      });
      return true;
    }
    if (
      args.subscriptionStatus === "incomplete" &&
      (existing?.subscriptionStatus === "active" ||
        existing?.subscriptionStatus === "trialing")
    ) {
      L.debug(
        "provisional subscription cannot replace an active subscription",
        {
          customerId: args.customerId,
          subscriptionId: args.subscriptionId,
          currentSubscriptionId: existing.stripeSubscriptionId,
          currentSubscriptionStatus: existing.subscriptionStatus,
        },
      );
      return true;
    }
    if (
      checkoutWouldReplaceWithSameOrLowerTier({
        currentTier: existing?.tier,
        targetTier: args.tier,
      })
    ) {
      L.warn("subscription binding rejected tier replacement", {
        customerId: args.customerId,
        subscriptionId: args.subscriptionId,
        currentTier: existing?.tier ?? null,
        targetTier: args.tier,
        reason: checkoutTierConflictMessage({
          currentTier: existing?.tier,
          targetTier: args.tier,
        }),
      });
      return true;
    }

    return false;
  },
);

function isClerkNotFound(error: unknown): boolean {
  if (typeof error !== "object" || error === null) {
    return false;
  }
  return (
    Reflect.get(error, "statusCode") === 404 ||
    Reflect.get(error, "code") === "NOT_FOUND" ||
    Reflect.get(error, "name") === "NotFoundError"
  );
}

async function clerkOrganizationExists(
  clerk: ClerkClient,
  orgId: string,
): Promise<boolean> {
  const result = await settle(
    clerk.organizations.getOrganization({ organizationId: orgId }),
  );
  if (result.ok) {
    return true;
  }
  if (isClerkNotFound(result.error)) {
    return false;
  }
  throw result.error;
}

function metadataPlanEntitlementRows(orgId: string) {
  return orgTierSchema.options.map((tier) => {
    const values = orgPlanEntitlementValues(
      { orgId, tier, source: "org_metadata_migration" },
      { stripeSubscriptionId: null, sourceMetadata: {} },
    );
    return sql`(${values.planKey}, ${values.planRank}::integer,
      ${values.source}, ${values.status}, ${values.baseConcurrencyLimit}::integer,
      ${values.canBuyConcurrency}::boolean, ${values.canBuyCredits}::boolean,
      ${values.showUsagePack}::boolean, ${values.autoRechargeAllowed}::boolean,
      ${values.restrictedBuiltInModels}::boolean,
      ${values.workflowWebhookTriggerAllowed}::boolean,
      ${values.audioLifetimeLimit}::integer, ${values.audioDailyRateLimit}::integer,
      ${values.audioDailyDurationSeconds}::integer, ${values.stripeSubscriptionId},
      ${values.stripePriceId},
      ${sql.param(values.currentPeriodStart, orgPlanEntitlements.currentPeriodStart)}::timestamp,
      ${sql.param(values.currentPeriodEnd, orgPlanEntitlements.currentPeriodEnd)}::timestamp,
      ${sql.param(values.cancelAt, orgPlanEntitlements.cancelAt)}::timestamp,
      ${sql.param(values.expiresAt, orgPlanEntitlements.expiresAt)}::timestamp,
      ${sql.param(values.sourceMetadata, orgPlanEntitlements.sourceMetadata)}::jsonb,
      ${sql.param(values.updatedAt, orgPlanEntitlements.updatedAt)}::timestamp)`;
  });
}

const bindStripeCustomerFromMetadata$ = command(
  async (
    { get, set },
    args: { readonly customerId: string } & (
      | { readonly subscriptionId: string }
      | { readonly invoiceId: string; readonly expectedOrgId: string }
    ),
  ): Promise<boolean> => {
    const expectedOrgId =
      "expectedOrgId" in args ? args.expectedOrgId : undefined;
    const readDb = get(db$);
    const [knownCustomer] = await readDb
      .select({ orgId: orgMetadata.orgId })
      .from(orgMetadata)
      .where(eq(orgMetadata.stripeCustomerId, args.customerId))
      .limit(1);
    if (knownCustomer) {
      return (
        expectedOrgId === undefined || knownCustomer.orgId === expectedOrgId
      );
    }

    const stripe = getStripeClient();
    const customer = await stripe.customers.retrieve(args.customerId);
    if ("deleted" in customer && customer.deleted) {
      L.warn("stripe customer was deleted before org binding", {
        ...args,
      });
      return false;
    }

    const orgId = customer.metadata.orgId;
    if (!orgId || (expectedOrgId !== undefined && orgId !== expectedOrgId)) {
      L.warn("stripe customer has missing or mismatched org metadata", {
        ...args,
      });
      return false;
    }

    const [existingOrg] = await readDb
      .select({ orgId: orgMetadata.orgId })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, orgId))
      .limit(1);
    if (!existingOrg && !(await clerkOrganizationExists(get(clerk$), orgId))) {
      L.warn("stripe customer metadata references missing Clerk org", {
        ...args,
        orgId,
      });
      return false;
    }

    const db = set(writeDb$);
    // Bootstrap may create the row after the existence check. Let the upsert
    // decide binding atomically without replacing another customer's ownership.
    const metadata = db.$with("metadata").as(
      db
        .insert(orgMetadataCanonicalWrites)
        .values({ orgId, stripeCustomerId: args.customerId })
        .onConflictDoUpdate({
          target: orgMetadataCanonicalWrites.orgId,
          set: { stripeCustomerId: args.customerId, updatedAt: nowDate() },
          setWhere: or(
            isNull(orgMetadataCanonicalWrites.stripeCustomerId),
            eq(orgMetadataCanonicalWrites.stripeCustomerId, args.customerId),
          ),
        })
        .returning({ orgId: orgMetadata.orgId, tier: orgMetadata.tier }),
    );
    // Capture the canonical JS stamps before the parent round trip. Unknown
    // returned tiers have no values row; existing entitlements are never changed.
    const entitlementRows = metadataPlanEntitlementRows(orgId);
    const entitlement = db.$with("default_entitlement", {}).as(sql`
    INSERT INTO ${orgPlanEntitlements} (
      org_id, plan_key, plan_rank, source, status, base_concurrency_limit,
      can_buy_concurrency, can_buy_credits, show_usage_pack, auto_recharge_allowed,
      restricted_built_in_models, workflow_webhook_trigger_allowed,
      audio_lifetime_limit, audio_daily_rate_limit, audio_daily_duration_seconds,
      stripe_subscription_id, stripe_price_id, current_period_start,
      current_period_end, cancel_at, expires_at, source_metadata, updated_at
    ) SELECT ${metadata.orgId}, entitlement_values.* FROM ${metadata}
      JOIN (VALUES ${sql.join(entitlementRows, sql`, `)}) AS entitlement_values (
        plan_key, plan_rank, source, status, base_concurrency_limit,
        can_buy_concurrency, can_buy_credits, show_usage_pack, auto_recharge_allowed,
        restricted_built_in_models, workflow_webhook_trigger_allowed,
        audio_lifetime_limit, audio_daily_rate_limit, audio_daily_duration_seconds,
        stripe_subscription_id, stripe_price_id, current_period_start,
        current_period_end, cancel_at, expires_at, source_metadata, updated_at
      ) ON ${eq(metadata.tier, sql`entitlement_values.plan_key`)}
    ON CONFLICT (org_id) DO NOTHING
  `);
    const rows = await db
      .with(metadata, entitlement)
      .select({ orgId: metadata.orgId, tier: metadata.tier })
      .from(metadata);
    const bound = rows.length > 0;
    if (bound) {
      return true;
    }

    const [org] = await readDb
      .select({ stripeCustomerId: orgMetadata.stripeCustomerId })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, orgId))
      .limit(1);

    L.warn("stripe customer metadata could not bind org", {
      ...args,
      orgId,
      existingStripeCustomerId: org?.stripeCustomerId ?? null,
    });
    return false;
  },
);

const invoicePaidOrgForCustomerOrMetadata$ = command(
  async (
    { get, set },
    args: { readonly customerId: string; readonly subscriptionId: string },
  ): Promise<InvoicePaidOrg | null> => {
    const [org] = await get(db$)
      .select({
        orgId: orgMetadata.orgId,
        lastProcessedInvoiceId: orgMetadata.lastProcessedInvoiceId,
        stripeSubscriptionId: orgMetadata.stripeSubscriptionId,
        subscriptionStatus: orgMetadata.subscriptionStatus,
        tier: orgMetadata.tier,
      })
      .from(orgMetadata)
      .where(eq(orgMetadata.stripeCustomerId, args.customerId))
      .limit(1);

    if (org) {
      return org;
    }
    const bound = await set(bindStripeCustomerFromMetadata$, args);
    if (!bound) {
      return null;
    }
    const [boundOrg] = await get(db$)
      .select({
        orgId: orgMetadata.orgId,
        lastProcessedInvoiceId: orgMetadata.lastProcessedInvoiceId,
        stripeSubscriptionId: orgMetadata.stripeSubscriptionId,
        subscriptionStatus: orgMetadata.subscriptionStatus,
        tier: orgMetadata.tier,
      })
      .from(orgMetadata)
      .where(eq(orgMetadata.stripeCustomerId, args.customerId))
      .limit(1);

    return boundOrg ?? null;
  },
);

interface ConcurrencyInvoiceEntitlementValue {
  readonly orgId: string;
  readonly stripeSubscriptionId: string;
  readonly stripeInvoiceId: string;
  readonly stripeInvoiceLineId: string;
  readonly stripePriceId: string;
  readonly slots: number;
  readonly startsAt: Date;
  readonly expiresAt: Date;
}

function concurrencyInvoiceEntitlementValue(args: {
  readonly invoice: InvoiceInput;
  readonly line: InvoiceLineInput;
  readonly index: number;
  readonly orgId: string;
  readonly subscriptionId: string;
}): ConcurrencyInvoiceEntitlementValue | null {
  const priceId = invoiceLinePriceId(args.line);
  const startsAtUnix = args.line.period.start;
  const expiresAtUnix = args.line.period.end;
  const slots = invoiceLineQuantity(args.line);
  if (
    !priceId ||
    typeof startsAtUnix !== "number" ||
    typeof expiresAtUnix !== "number" ||
    !slots
  ) {
    L.warn("concurrency invoice line missing price or period", {
      invoiceId: args.invoice.id,
      orgId: args.orgId,
      lineId: args.line.id ?? null,
      hasPriceId: Boolean(priceId),
      hasPeriodStart: typeof startsAtUnix === "number",
      hasPeriodEnd: typeof expiresAtUnix === "number",
      hasPositiveQuantity: slots !== null,
    });
    return null;
  }

  return {
    orgId: args.orgId,
    stripeSubscriptionId: args.subscriptionId,
    stripeInvoiceId: args.invoice.id,
    stripeInvoiceLineId: invoiceLineId(args.invoice, args.line, args.index),
    stripePriceId: priceId,
    slots,
    startsAt: new Date(startsAtUnix * 1000),
    expiresAt: new Date(expiresAtUnix * 1000),
  };
}

const prepareConcurrencyInvoiceEntitlements$ = command(
  async (
    { set },
    invoice: InvoiceInput,
  ): Promise<
    | PaidWebhookOutcome
    | {
        readonly orgId: string;
        readonly subscriptionId: string;
        readonly values: readonly ConcurrencyInvoiceEntitlementValue[];
      }
  > => {
    const lines = concurrencyInvoiceLines(invoice);
    const hasConcurrencyPurpose = invoiceHasConcurrencyPurpose(invoice);
    if (lines.length === 0 && !hasConcurrencyPurpose) {
      return { handled: false, drainOrgId: null };
    }

    const subscriptionId = subscriptionIdFromInvoice(invoice);
    if (!subscriptionId) {
      L.warn("concurrency invoice.paid without subscription; skipping", {
        invoiceId: invoice.id,
      });
      return { handled: true, drainOrgId: null };
    }

    const customerId = customerIdFromInvoice(invoice);
    if (!customerId) {
      L.warn("concurrency invoice.paid without customer ID", {
        invoiceId: invoice.id,
      });
      return { handled: true, drainOrgId: null };
    }

    const org = await set(invoicePaidOrgForCustomerOrMetadata$, {
      customerId,
      subscriptionId,
    });
    if (!org) {
      L.warn("concurrency invoice.paid for unknown customer", {
        customerId,
        invoiceId: invoice.id,
        subscriptionId,
      });
      return { handled: true, drainOrgId: null };
    }

    const values = lines.flatMap(({ line, index }) => {
      const value = concurrencyInvoiceEntitlementValue({
        invoice,
        line,
        index,
        orgId: org.orgId,
        subscriptionId,
      });
      return value ? [value] : [];
    });

    if (values.length === 0) {
      L.warn("concurrency invoice.paid had no usable entitlement lines", {
        invoiceId: invoice.id,
        orgId: org.orgId,
        subscriptionId,
      });
    }

    return { orgId: org.orgId, subscriptionId, values };
  },
);

interface PreparedConcurrencyInvoice {
  readonly invoiceId: string;
  readonly orgId: string;
  readonly subscriptionId: string;
  readonly values: readonly ConcurrencyInvoiceEntitlementValue[];
}

class ConcurrencyProjectionChangedError extends Error {
  constructor() {
    super("Concurrency subscription changed during invoice reconciliation");
  }
}

function retiredConcurrencyState(
  known: { readonly stripePriceId: string; readonly slots: number } | undefined,
): ConcurrencySubscriptionState | null {
  if (!known) {
    return null;
  }
  return {
    stripePriceId: known.stripePriceId,
    slots: known.slots,
    subscriptionStatus: "canceled",
    currentPeriodEnd: nowDate(),
    cancelAtPeriodEnd: false,
    hasSchedule: false,
  };
}

/** Preserve partial-insert defaults and publish invoice lines only with a projection. */
function concurrencyInvoiceEntitlementsInsertSql(
  projectionRows: SQL,
  values: readonly ConcurrencyInvoiceEntitlementValue[],
): SQL {
  const rows = values.map((value) => {
    return sql`(
      ${sql.param(value.orgId, orgConcurrencyEntitlements.orgId)}::text,
      ${sql.param(value.stripeSubscriptionId, orgConcurrencyEntitlements.stripeSubscriptionId)}::text,
      ${sql.param(value.stripeInvoiceId, orgConcurrencyEntitlements.stripeInvoiceId)}::text,
      ${sql.param(value.stripeInvoiceLineId, orgConcurrencyEntitlements.stripeInvoiceLineId)}::text,
      ${sql.param(value.stripePriceId, orgConcurrencyEntitlements.stripePriceId)}::text,
      ${sql.param(value.slots, orgConcurrencyEntitlements.slots)}::integer,
      ${sql.param(value.startsAt, orgConcurrencyEntitlements.startsAt)}::timestamp,
      ${sql.param(value.expiresAt, orgConcurrencyEntitlements.expiresAt)}::timestamp
    )`;
  });
  // Drizzle insert-select requires every column; retain the database-owned UUID
  // and created_at defaults instead of manufacturing either value in application code.
  return sql`INSERT INTO ${orgConcurrencyEntitlements} (
    ${sql.identifier(orgConcurrencyEntitlements.orgId.name)},
    ${sql.identifier(orgConcurrencyEntitlements.stripeSubscriptionId.name)},
    ${sql.identifier(orgConcurrencyEntitlements.stripeInvoiceId.name)},
    ${sql.identifier(orgConcurrencyEntitlements.stripeInvoiceLineId.name)},
    ${sql.identifier(orgConcurrencyEntitlements.stripePriceId.name)},
    ${sql.identifier(orgConcurrencyEntitlements.slots.name)},
    ${sql.identifier(orgConcurrencyEntitlements.startsAt.name)},
    ${sql.identifier(orgConcurrencyEntitlements.expiresAt.name)}
  ) SELECT invoice_rows.org_id, invoice_rows.stripe_subscription_id,
    invoice_rows.stripe_invoice_id, invoice_rows.stripe_invoice_line_id,
    invoice_rows.stripe_price_id, invoice_rows.slots,
    invoice_rows.starts_at, invoice_rows.expires_at
  FROM (VALUES ${sql.join(rows, sql`, `)}) AS invoice_rows(
    org_id, stripe_subscription_id, stripe_invoice_id, stripe_invoice_line_id,
    stripe_price_id, slots, starts_at, expires_at
  ) CROSS JOIN (${projectionRows}) AS published_projection
  WHERE true
  ON CONFLICT DO NOTHING`;
}

const publishConcurrencyInvoice$ = command(
  async (
    { set },
    prepared: PreparedConcurrencyInvoice,
  ): Promise<PaidWebhookOutcome> => {
    const { orgId, subscriptionId, values } = prepared;
    const db = set(writeDb$);
    const [existing] = await db
      .select({
        subscriptionId: orgConcurrencySubscriptions.stripeSubscriptionId,
        stripePriceId: orgConcurrencySubscriptions.stripePriceId,
        slots: orgConcurrencySubscriptions.slots,
        rowVersion: sql`${orgConcurrencySubscriptions}.xmin::text`.mapWith(
          pgTextDecoder,
        ),
        updatedAtText:
          sql`${orgConcurrencySubscriptions.updatedAt}::text`.mapWith(
            pgTextDecoder,
          ),
      })
      .from(orgConcurrencySubscriptions)
      .where(
        eq(orgConcurrencySubscriptions.stripeSubscriptionId, subscriptionId),
      )
      .limit(1);
    if (!existing && values.length === 0) {
      return { handled: true, drainOrgId: orgId };
    }
    const originalVersion = and(
      eq(orgConcurrencySubscriptions.stripeSubscriptionId, subscriptionId),
      existing
        ? and(
            eq(
              orgConcurrencySubscriptions.updatedAt,
              sql`${existing.updatedAtText}::timestamp`,
            ),
            sql`${orgConcurrencySubscriptions}.xmin::text = ${existing.rowVersion}`,
          )
        : undefined,
    );
    // Snapshot and Stripe I/O complete before entering the bounded SQL commit.
    const state = await retrieveConcurrencySubscriptionState(subscriptionId);
    const projectionState =
      state ?? retiredConcurrencyState(existing ?? values.at(-1));
    if (!projectionState) {
      return { handled: true, drainOrgId: orgId };
    }
    const projection = {
      orgId: orgId,
      stripePriceId: projectionState.stripePriceId,
      slots: projectionState.slots,
      subscriptionStatus: projectionState.subscriptionStatus,
      currentPeriodEnd: projectionState.currentPeriodEnd,
      cancelAtPeriodEnd: projectionState.cancelAtPeriodEnd,
      ...(!state ? { scheduledSlots: null, scheduledChangeAt: null } : {}),
    };
    const published = db.$with("published_concurrency_projection").as(
      existing
        ? db
            .update(orgConcurrencySubscriptions)
            .set({
              ...projection,
              updatedAt: concurrencySubscriptionUpdatedAt(nowDate()),
            })
            .where(originalVersion)
            .returning({ id: orgConcurrencySubscriptions.stripeSubscriptionId })
        : db
            .insert(orgConcurrencySubscriptions)
            .values({
              ...projection,
              stripeSubscriptionId: subscriptionId,
              updatedAt: nowDate(),
            })
            .onConflictDoNothing({
              target: orgConcurrencySubscriptions.stripeSubscriptionId,
            })
            .returning({
              id: orgConcurrencySubscriptions.stripeSubscriptionId,
            }),
    );
    // A stale projection returns no row, so no invoice identity is consumed.
    // Any entitlement failure also rolls back the projection in this statement.
    const entitlements =
      values.length === 0
        ? []
        : [
            db
              .$with("published_concurrency_invoice_lines", {})
              .as(
                concurrencyInvoiceEntitlementsInsertSql(
                  db.select({ id: published.id }).from(published).getSQL(),
                  values,
                ),
              ),
          ];
    const written = await db
      .with(published, ...entitlements)
      .select({ id: published.id })
      .from(published);
    if (written.length === 0) {
      // Stripe retries the entire delivery against current state, as before.
      throw new ConcurrencyProjectionChangedError();
    }

    return { handled: true, drainOrgId: orgId };
  },
);

const reconcileConcurrencyInvoice$ = command(
  async (
    { set },
    prepared: PreparedConcurrencyInvoice,
  ): Promise<PaidWebhookOutcome> => {
    // One conditional publication. A contending delivery that changed the
    // projection makes this one fail as a whole; Stripe redelivers it against
    // the committed state. No in-process re-run.
    return await set(publishConcurrencyInvoice$, prepared);
  },
);

type BindSubscriptionToCustomerOrgArgs = {
  readonly customerId: string;
  readonly subscription: SubscriptionInput;
} & (
  | { readonly source: "checkout.session.completed" }
  | { readonly source: "customer.subscription.created" }
);

type PlanInvoiceWallet = typeof orgMetadata.$inferSelect;

function isOtherCurrentPlanWallet(
  wallet: PlanInvoiceWallet | undefined,
  publication: LegacyPlanInvoice,
): wallet is PlanInvoiceWallet & { stripeSubscriptionId: string } {
  return (
    !!wallet?.stripeSubscriptionId &&
    wallet.stripeSubscriptionId !== publication.subscriptionId &&
    wallet.lastProcessedInvoiceId !== publication.invoiceId &&
    (wallet.subscriptionStatus === "active" ||
      wallet.subscriptionStatus === "trialing" ||
      wallet.subscriptionStatus === "past_due")
  );
}

const bindSubscriptionToCustomerOrg$ = command(
  async (
    { set },
    args: BindSubscriptionToCustomerOrgArgs,
  ): Promise<readonly string[]> => {
    const db = set(writeDb$);
    if (!archivedSubscriptionHasSurvivingPlan(args.subscription)) {
      return [];
    }
    if (
      args.source === "customer.subscription.created" &&
      !(await set(bindStripeCustomerFromMetadata$, {
        customerId: args.customerId,
        subscriptionId: args.subscription.id,
      }))
    ) {
      return [];
    }

    const planItem = knownBillingPlanPriceItem(args.subscription.items.data);
    const tier = planItem ? tierForKnownPlanPrice(planItem.price) : null;
    if (!planItem || !tier) {
      const firstPriceId = args.subscription.items.data[0]?.price.id;
      if (firstPriceId && isConcurrencyPriceId(firstPriceId)) {
        return [];
      }
      L.debug("subscription has no known plan item", {
        subscriptionId: args.subscription.id,
        source: args.source,
      });
      return [];
    }
    if (
      await set(shouldSkipSubscriptionBinding$, {
        customerId: args.customerId,
        subscriptionId: args.subscription.id,
        subscriptionStatus: args.subscription.status,
        tier,
      })
    ) {
      return [];
    }

    const rows = await db
      .update(orgMetadata)
      .set({
        stripeSubscriptionId: args.subscription.id,
        subscriptionStatus: args.subscription.status,
        cancelAtPeriodEnd: subscriptionWillCancel(args.subscription),
        updatedAt: nowDate(),
      })
      .where(eq(orgMetadata.stripeCustomerId, args.customerId))
      .returning({ orgId: orgMetadata.orgId });

    if (rows.length === 0) {
      L.warn("subscription customer has no matching org", {
        customerId: args.customerId,
        subscriptionId: args.subscription.id,
        source: args.source,
      });
    }
    return rows.map((row) => {
      return row.orgId;
    });
  },
);

function tierFromSubscription(subscription: StripeSubscription) {
  if (!archivedSubscriptionHasSurvivingPlan(subscription)) {
    return null;
  }
  const planItem = knownBillingPlanPriceItem(subscription.items.data);
  if (!planItem) {
    return null;
  }
  return tierForKnownPlanPrice(planItem.price);
}

function isReplaceablePlanSubscription(args: {
  readonly newSubscriptionId: string;
  readonly subscription: StripeSubscription;
  readonly targetTier: BillingSubscriptionTier;
}): boolean {
  const subscription = args.subscription;
  const currentTier = tierFromSubscription(subscription);
  const replacesTier = args.targetTier === "team" && currentTier === "pro";
  return (
    subscription.id !== args.newSubscriptionId &&
    (subscription.status === "active" || subscription.status === "trialing") &&
    replacesTier
  );
}

async function replacedPlanSubscriptionIdsForCustomer(args: {
  readonly customerId: string;
  readonly newSubscriptionId: string;
  readonly targetTier: BillingSubscriptionTier;
}): Promise<readonly string[]> {
  if (args.targetTier !== "team") {
    return [];
  }

  const stripe = getStripeClient();
  const subscriptions = await listAllStripeSubscriptions(stripe, {
    customer: args.customerId,
    status: "all",
  });

  return subscriptions
    .filter((subscription) => {
      return isReplaceablePlanSubscription({
        newSubscriptionId: args.newSubscriptionId,
        subscription,
        targetTier: args.targetTier,
      });
    })
    .map((subscription) => {
      return subscription.id;
    });
}

async function cancelReplacedPlanSubscriptions(args: {
  readonly orgId: string;
  readonly invoiceId: string;
  readonly oldSubscriptionIds: readonly string[];
  readonly newSubscriptionId: string;
}): Promise<void> {
  const stripe = getStripeClient();
  for (const oldSubscriptionId of new Set(args.oldSubscriptionIds)) {
    const cancelResult = await settle(
      stripe.subscriptions.cancel(oldSubscriptionId, {
        invoice_now: false,
        prorate: false,
      }),
    );
    if (!cancelResult.ok) {
      if (!isStripeResourceMissingError(cancelResult.error)) {
        throw cancelResult.error;
      }
      L.warn("replaced plan subscription is already absent", {
        orgId: args.orgId,
        invoiceId: args.invoiceId,
        oldSubscriptionId,
        newSubscriptionId: args.newSubscriptionId,
      });
      continue;
    }
    L.debug("canceled replaced plan subscription after invoice paid", {
      orgId: args.orgId,
      invoiceId: args.invoiceId,
      oldSubscriptionId,
      newSubscriptionId: args.newSubscriptionId,
    });
  }
}

function isLiveMainSubscription(subscription: StripeSubscription): boolean {
  return (
    (subscription.status === "active" ||
      subscription.status === "trialing" ||
      subscription.status === "past_due") &&
    tierFromSubscription(subscription) !== null
  );
}

function invoiceLineQuantity(line: InvoiceLineInput): number | null {
  if (line.quantity === undefined || line.quantity === null) {
    return 1;
  }
  return line.quantity > 0 ? line.quantity : null;
}

function invoiceLineId(
  invoice: InvoiceInput,
  line: InvoiceLineInput,
  index: number,
): string {
  return line.id ?? `${invoice.id}:${index}`;
}

function invoiceHasConcurrencyPurpose(invoice: InvoiceInput): boolean {
  return (
    invoice.metadata?.purpose === CONCURRENCY_SUBSCRIPTION_PURPOSE ||
    invoice.parent?.subscription_details?.metadata?.purpose ===
      CONCURRENCY_SUBSCRIPTION_PURPOSE
  );
}

function invoiceLineCreditsPreviousItems(line: InvoiceLineInput): boolean {
  const subscriptionCreditedItems =
    line.parent?.subscription_item_details?.proration_details?.credited_items;
  const invoiceCreditedItems =
    line.parent?.invoice_item_details?.proration_details?.credited_items;
  return (
    (subscriptionCreditedItems !== undefined &&
      subscriptionCreditedItems !== null) ||
    (invoiceCreditedItems !== undefined && invoiceCreditedItems !== null)
  );
}

function concurrencyInvoiceLines(
  invoice: InvoiceInput,
): readonly { readonly line: InvoiceLineInput; readonly index: number }[] {
  return invoice.lines.data.flatMap((line, index) => {
    const priceId = invoiceLinePriceId(line);
    return priceId &&
      isConcurrencyPriceId(priceId) &&
      invoiceLineQuantity(line) !== null &&
      !invoiceLineCreditsPreviousItems(line) &&
      (line.amount === undefined || line.amount === null || line.amount >= 0)
      ? [{ line, index }]
      : [];
  });
}

function subscriptionPeriodEndFromInvoice(
  invoice: InvoiceInput,
  orgId: string,
  planPriceId: string,
): Date {
  const subscriptionLine = invoice.lines.data.find((line) => {
    return (
      line.parent?.type === "subscription_item_details" &&
      invoiceLinePriceId(line) === planPriceId
    );
  });
  const periodEndUnix = subscriptionLine?.period.end;
  if (!periodEndUnix) {
    throw new Error(
      `invoice.paid has no subscription line item with period.end (invoiceId=${invoice.id}, orgId=${orgId})`,
    );
  }
  return new Date(periodEndUnix * 1000);
}

function subscriptionPeriodStartFromInvoice(
  invoice: InvoiceInput,
  planPriceId: string,
): Date | null {
  const periodStartUnix = invoice.lines.data.find((line) => {
    return (
      line.parent?.type === "subscription_item_details" &&
      invoiceLinePriceId(line) === planPriceId
    );
  })?.period.start;
  return typeof periodStartUnix === "number"
    ? new Date(periodStartUnix * 1000)
    : null;
}

async function subscriptionInvoiceDetails(
  invoice: InvoiceInput,
  args: {
    readonly subscriptionId: string;
    readonly orgId: string;
  },
): Promise<SubscriptionInvoiceDetails | null> {
  const stripe = getStripeClient();
  const subscription = await stripe.subscriptions.retrieve(args.subscriptionId);
  if (!archivedSubscriptionHasSurvivingPlan(subscription)) {
    return null;
  }
  const planItem = knownBillingPlanPriceItem(subscription.items.data);
  const tier = planItem ? tierForKnownPlanPrice(planItem.price) : null;
  if (!planItem || !tier) {
    L.debug("subscription has no known plan item", {
      subscriptionId: args.subscriptionId,
    });
    return null;
  }
  const priceId = planItem.price.id;
  const usagePackPlan = isUsagePackPlanPriceId(priceId);

  const hasPlanInvoiceLine = invoice.lines.data.some((line) => {
    return (
      line.parent?.type === "subscription_item_details" &&
      invoiceLinePriceId(line) === priceId
    );
  });
  if (!hasPlanInvoiceLine) {
    return null;
  }

  const credits = usagePackPlan ? 0 : monthlyCreditsForTier(tier);
  if (credits <= 0 && !usagePackPlan) {
    L.warn("no credits to grant for tier", {
      tier,
      invoiceId: invoice.id,
      orgId: args.orgId,
    });
    return null;
  }

  const periodEndDate = subscriptionPeriodEndFromInvoice(
    invoice,
    args.orgId,
    priceId,
  );
  const scheduledEndDate =
    (await subscriptionScheduledEnd(stripe, subscription)) ??
    (subscriptionWillCancel(subscription) ? periodEndDate : null);
  return {
    subscription,
    tier,
    priceId,
    credits,
    periodStartDate: subscriptionPeriodStartFromInvoice(invoice, priceId),
    periodEndDate,
    scheduledEndDate,
    expiresAt: subscriptionCreditExpiresAt(subscription, periodEndDate),
  };
}

const handleCheckoutCompleted$ = command(
  async (
    { set },
    session: CheckoutSessionInput,
    paidAt: Date,
    signal: AbortSignal,
  ): Promise<CheckoutCompletedOutcome> => {
    if (isArchivedBillingMetadata(session.metadata)) {
      return { drainOrgId: null, orgIds: [] };
    }

    const usagePackInvitation = await set(
      handleUsagePackInvitationCheckoutPaid$,
      session,
      paidAt,
      signal,
    );
    signal.throwIfAborted();
    if (usagePackInvitation.handled) {
      return {
        drainOrgId: null,
        orgIds: usagePackInvitation.orgId ? [usagePackInvitation.orgId] : [],
        marketingRewardEventId: usagePackInvitation.marketingRewardEventId,
      };
    }

    if (session.metadata?.purpose === "credit_purchase") {
      const invoiceId = checkoutSessionInvoiceId(session);
      if (!invoiceId) {
        const drainOrgId = await set(
          handleCreditPurchaseCompleted$,
          session,
          signal,
        );
        return {
          drainOrgId,
          orgIds: drainOrgId === null ? [] : [drainOrgId],
        };
      }

      L.debug("credit_purchase checkout completed; waiting for invoice.paid", {
        sessionId: session.id,
        invoiceId,
        paymentStatus: session.payment_status ?? null,
      });
      return { drainOrgId: null, orgIds: [] };
    }

    if (session.metadata?.purpose === CONCURRENCY_SUBSCRIPTION_PURPOSE) {
      return { drainOrgId: null, orgIds: [] };
    }

    const checkoutContext = checkoutSubscriptionContext(session);
    if (!checkoutContext) {
      return { drainOrgId: null, orgIds: [] };
    }
    const { customerId, subscriptionId } = checkoutContext;

    const stripe = getStripeClient();
    const subscription = await stripe.subscriptions.retrieve(subscriptionId);
    signal.throwIfAborted();
    if (isArchivedBillingMetadata(subscription.metadata)) {
      return { drainOrgId: null, orgIds: [] };
    }
    const usagePackOutcome = await set(
      handleUsagePackCheckoutCompleted$,
      session,
      subscription,
      signal,
    );
    signal.throwIfAborted();
    const orgIds = await set(bindSubscriptionToCustomerOrg$, {
      customerId,
      subscription: usagePackOutcome.subscription ?? subscription,
      source: "checkout.session.completed",
    });
    signal.throwIfAborted();
    return {
      drainOrgId: null,
      orgIds: [
        ...new Set([
          ...orgIds,
          ...(usagePackOutcome.orgId ? [usagePackOutcome.orgId] : []),
        ]),
      ],
    };
  },
);

const handlePaidCheckoutSession$ = command(
  async (
    { set },
    session: CheckoutSessionInput,
    paidAt: Date,
    signal: AbortSignal,
  ): Promise<CheckoutCompletedOutcome> => {
    const setupResult = await set(
      handleBillingSetupCheckoutCompleted$,
      session,
      signal,
    );
    signal.throwIfAborted();
    return (
      setupResult ??
      (await set(handleCheckoutCompleted$, session, paidAt, signal))
    );
  },
);

const handleSubscriptionCreatedLegacy$ = command(
  async (
    { set },
    subscription: SubscriptionInput,
  ): Promise<readonly string[]> => {
    const customerId = customerIdFromSubscription(subscription);
    if (!customerId) {
      L.warn("customer.subscription.created without customer ID", {
        subscriptionId: subscription.id,
      });
      return [];
    }

    return await set(bindSubscriptionToCustomerOrg$, {
      customerId,
      subscription,
      source: "customer.subscription.created",
    });
  },
);

const handleSubscriptionCreated$ = command(
  async (
    { set },
    subscription: SubscriptionInput,
  ): Promise<readonly string[]> => {
    if (isArchivedBillingMetadata(subscription.metadata)) {
      return [];
    }
    const usagePackOutcome = await set(
      handleUsagePackSubscriptionCreated$,
      subscription,
    );
    const orgIds = await set(
      handleSubscriptionCreatedLegacy$,
      usagePackOutcome.subscription ?? subscription,
    );
    return [
      ...new Set([
        ...orgIds,
        ...(usagePackOutcome.orgId ? [usagePackOutcome.orgId] : []),
      ]),
    ];
  },
);

const handlePlanSubscriptionInvoicePaid$ = command(
  async (
    { set },
    args: {
      readonly invoice: InvoiceInput;
      readonly concurrencyResult: PaidWebhookOutcome;
      readonly fallbackDrainOrgId: string | null;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = set(writeDb$);
    const { invoice, concurrencyResult, fallbackDrainOrgId } = args;
    const subscriptionId = subscriptionIdFromInvoice(invoice);
    if (!subscriptionId) {
      L.warn("invoice.paid without subscription; skipping", {
        invoiceId: invoice.id,
      });
      return concurrencyResult.drainOrgId ?? fallbackDrainOrgId;
    }

    const customerId = customerIdFromInvoice(invoice);
    if (!customerId) {
      L.warn("invoice.paid without customer ID", { invoiceId: invoice.id });
      return concurrencyResult.drainOrgId ?? fallbackDrainOrgId;
    }

    const org = await set(invoicePaidOrgForCustomerOrMetadata$, {
      customerId,
      subscriptionId,
    });
    signal.throwIfAborted();
    if (!org) {
      L.warn("invoice.paid for unknown customer", {
        customerId,
        invoiceId: invoice.id,
      });
      return concurrencyResult.drainOrgId ?? fallbackDrainOrgId;
    }
    if (
      concurrencyResult.handled &&
      org.stripeSubscriptionId !== subscriptionId
    ) {
      return concurrencyResult.drainOrgId ?? fallbackDrainOrgId;
    }

    const details = await subscriptionInvoiceDetails(invoice, {
      subscriptionId,
      orgId: org.orgId,
    });
    signal.throwIfAborted();
    if (!details) {
      return concurrencyResult.drainOrgId ?? fallbackDrainOrgId;
    }

    const publication = {
      invoiceId: invoice.id,
      customerId,
      subscriptionId,
      orgId: org.orgId,
      details,
    };
    const planInvoiceIsDuplicateInitialPurchase =
      async (): Promise<boolean> => {
        const [wallet] = await db
          .select()
          .from(orgMetadata)
          .where(eq(orgMetadata.orgId, publication.orgId));
        return (
          isOtherCurrentPlanWallet(wallet, publication) &&
          (wallet.currentPeriodEnd === null ||
            wallet.currentPeriodEnd > nowDate()) &&
          (await areDuplicateInitialPurchases(
            publication.subscriptionId,
            wallet.stripeSubscriptionId,
          ))
        );
      };

    const refundDuplicateInitialPlanPurchase = async (): Promise<boolean> => {
      // Only a subscription's first invoice can be a duplicate initial purchase.
      if (
        invoice.billing_reason !== "subscription_create" ||
        !(await planInvoiceIsDuplicateInitialPurchase())
      ) {
        return false;
      }
      await refundDuplicateSubscriptionInvoice(
        invoice,
        publication.subscriptionId,
      );
      return true;
    };

    if (await refundDuplicateInitialPlanPurchase()) {
      signal.throwIfAborted();
      return org.orgId;
    }
    const replacedSubscriptionIds =
      legacyPlanInvoiceAdmission(org, publication) === "rejected"
        ? []
        : await replacedPlanSubscriptionIdsForCustomer({
            customerId,
            newSubscriptionId: subscriptionId,
            targetTier: details.tier,
          });
    signal.throwIfAborted();
    const result = await set(publishLegacyPlanInvoice$, publication, signal);
    signal.throwIfAborted();
    if (!result.processed) {
      // A concurrent first purchase can publish between the check above and
      // this publication; the rejected loser is then refunded here instead.
      const refunded = await refundDuplicateInitialPlanPurchase();
      signal.throwIfAborted();
      return refunded
        ? org.orgId
        : (concurrencyResult.drainOrgId ?? fallbackDrainOrgId);
    }
    if (result.cancelReplaced) {
      await cancelReplacedPlanSubscriptions({
        orgId: org.orgId,
        invoiceId: invoice.id,
        newSubscriptionId: subscriptionId,
        oldSubscriptionIds: [
          ...replacedSubscriptionIds,
          ...(result.replacedSubscriptionId
            ? [result.replacedSubscriptionId]
            : []),
        ],
      });
      signal.throwIfAborted();
    }
    return org.orgId;
  },
);

const handleConcurrencyInvoicePaid$ = command(
  async (
    { set },
    invoice: InvoiceInput,
    signal: AbortSignal,
  ): Promise<PaidWebhookOutcome> => {
    const prepared = await set(prepareConcurrencyInvoiceEntitlements$, invoice);
    signal.throwIfAborted();
    return "handled" in prepared
      ? prepared
      : await set(reconcileConcurrencyInvoice$, {
          ...prepared,
          invoiceId: invoice.id,
        });
  },
);

const handleInvoicePaid$ = command(
  async (
    { set },
    invoice: InvoiceInput,
    signal: AbortSignal,
  ): Promise<{
    readonly orgId: string | null;
    readonly marketingRewardEventId?: string;
  }> => {
    const liveInvoice = await invoiceWithoutArchivedBillingLines(
      invoice,
      signal,
    );
    signal.throwIfAborted();
    if (!liveInvoice) {
      return { orgId: null };
    }
    invoice = liveInvoice;
    // Definitive archive roots own only the proven independent concurrency path.
    // Correlation handlers can re-fetch an unfiltered invoice, so never enter them.
    if (isArchivedBillingInvoice(invoice)) {
      return {
        orgId: (await set(handleConcurrencyInvoicePaid$, invoice, signal))
          .drainOrgId,
      };
    }
    const migrationResult = await set(
      handleUsagePackMigrationInvoicePaid$,
      invoice,
      signal,
    );
    signal.throwIfAborted();
    if (migrationResult.handled) {
      return { orgId: migrationResult.orgId };
    }

    const invitationResult = await set(
      handleUsagePackInvitationInvoicePaid$,
      invoice,
      signal,
    );
    signal.throwIfAborted();
    if (invitationResult.handled) {
      return {
        orgId: invitationResult.orgId,
        marketingRewardEventId: invitationResult.marketingRewardEventId,
      };
    }

    const usagePackResult = await set(
      handleUsagePackInvoicePaid$,
      invoice,
      signal,
    );
    signal.throwIfAborted();
    const invoiceLines = invoice.lines?.data ?? [];
    if (usagePackResult.handled) {
      const concurrencyResult = await set(
        handleConcurrencyInvoicePaid$,
        invoice,
        signal,
      );
      return { orgId: concurrencyResult.drainOrgId ?? usagePackResult.orgId };
    }
    const grantResult = await set(handleInvoiceGrantPaid$, invoice, signal);
    signal.throwIfAborted();
    if (grantResult.handled) {
      return { orgId: grantResult.drainOrgId };
    }

    if (!usagePackResult.handled) {
      const autoRechargeResult = await set(
        handleAutoRechargeInvoicePaid$,
        invoice,
        signal,
      );
      signal.throwIfAborted();
      if (autoRechargeResult.handled) {
        return { orgId: autoRechargeResult.drainOrgId };
      }

      const creditPurchaseResult = await set(
        handleCreditPurchaseInvoicePaid$,
        invoice,
        signal,
      );
      signal.throwIfAborted();
      if (creditPurchaseResult.handled) {
        return { orgId: creditPurchaseResult.drainOrgId };
      }
    }

    const hasPlanInvoiceLine = invoiceLines.some((line) => {
      const priceId = invoiceLinePriceId(line);
      return priceId ? tierForKnownPlanPrice({ id: priceId }) !== null : false;
    });
    const shouldHandlePlanInvoice =
      hasPlanInvoiceLine && !usagePackResult.handled;
    const componentDrainOrgId = usagePackResult.orgId;
    const planDrainOrgId = shouldHandlePlanInvoice
      ? await set(
          handlePlanSubscriptionInvoicePaid$,
          {
            invoice,
            concurrencyResult: { handled: false, drainOrgId: null },
            fallbackDrainOrgId: componentDrainOrgId,
          },
          signal,
        )
      : componentDrainOrgId;
    const concurrencyResult = await set(
      handleConcurrencyInvoicePaid$,
      invoice,
      signal,
    );
    return { orgId: concurrencyResult.drainOrgId ?? planDrainOrgId };
  },
);

/** Only the verified invoice.paid webhook can confirm a referral reward. */
const handlePaidInvoiceWebhook$ = command(
  async ({ set }, invoice: InvoiceInput, signal: AbortSignal) => {
    const result = await set(handleInvoicePaid$, invoice, signal);
    const { orgId } = result;
    signal.throwIfAborted();
    if (orgId) {
      await set(grantPaidFriendReferralRewards$, invoice, orgId, signal);
    }
    return result;
  },
);

const publishConcurrencySubscription$ = command(
  async (
    { set },
    subscription: SubscriptionInput,
  ): Promise<readonly string[]> => {
    const db = set(writeDb$);
    const [existing] = await db
      .select({
        orgId: orgConcurrencySubscriptions.orgId,
        rowVersion: sql`${orgConcurrencySubscriptions}.xmin::text`.mapWith(
          pgTextDecoder,
        ),
        cancelAtPeriodEnd: orgConcurrencySubscriptions.cancelAtPeriodEnd,
        scheduledSlots: orgConcurrencySubscriptions.scheduledSlots,
        updatedAtText:
          sql`${orgConcurrencySubscriptions.updatedAt}::text`.mapWith(
            pgTextDecoder,
          ),
      })
      .from(orgConcurrencySubscriptions)
      .where(
        eq(orgConcurrencySubscriptions.stripeSubscriptionId, subscription.id),
      )
      .limit(1);
    if (!existing) {
      return [];
    }

    // An equal quantity does not make an event current: cancellation, status,
    // renewal and schedule can change independently. Read Stripe for every
    // projection and publish only against the database snapshot it started from.
    const state = await retrieveConcurrencySubscriptionState(subscription.id);
    if (!state) {
      const rows = await db
        .update(orgConcurrencySubscriptions)
        .set({
          subscriptionStatus: "canceled",
          cancelAtPeriodEnd: false,
          scheduledSlots: null,
          scheduledChangeAt: null,
          currentPeriodEnd: nowDate(),
          updatedAt: concurrencySubscriptionUpdatedAt(nowDate()),
        })
        .where(
          and(
            eq(
              orgConcurrencySubscriptions.stripeSubscriptionId,
              subscription.id,
            ),
            eq(
              orgConcurrencySubscriptions.updatedAt,
              sql`${existing.updatedAtText}::timestamp`,
            ),
            sql`${orgConcurrencySubscriptions}.xmin::text = ${existing.rowVersion}`,
          ),
        )
        .returning({ orgId: orgConcurrencySubscriptions.orgId });
      if (rows.length === 0) {
        throw new Error(
          "Concurrency subscription changed during Stripe reconciliation",
        );
      }
      return rows.map((row) => {
        return row.orgId;
      });
    }

    const rows = await db
      .update(orgConcurrencySubscriptions)
      .set({
        stripePriceId: state.stripePriceId,
        slots: state.slots,
        subscriptionStatus: state.subscriptionStatus,
        currentPeriodEnd: state.currentPeriodEnd,
        cancelAtPeriodEnd:
          state.cancelAtPeriodEnd ||
          (existing.cancelAtPeriodEnd && state.hasSchedule),
        ...(existing.scheduledSlots === state.slots
          ? { scheduledSlots: null, scheduledChangeAt: null }
          : {}),
        updatedAt: concurrencySubscriptionUpdatedAt(nowDate()),
      })
      .where(
        and(
          eq(orgConcurrencySubscriptions.stripeSubscriptionId, subscription.id),
          eq(
            orgConcurrencySubscriptions.updatedAt,
            sql`${existing.updatedAtText}::timestamp`,
          ),
          sql`${orgConcurrencySubscriptions}.xmin::text = ${existing.rowVersion}`,
        ),
      )
      .returning({ orgId: orgConcurrencySubscriptions.orgId });

    if (rows.length === 0) {
      throw new Error(
        "Concurrency subscription changed during Stripe reconciliation",
      );
    }
    return rows.map((row) => {
      return row.orgId;
    });
  },
);

interface LegacyPlanPublication {
  readonly orgId: string;
  readonly subscription: SubscriptionInput;
  readonly previousAttributes: SubscriptionPreviousAttributes | undefined;
  readonly scheduledEnd: Date | null;
}

function legacyPlanPublication(args: Omit<LegacyPlanPublication, "orgId">) {
  const { subscription, previousAttributes, scheduledEnd } = args;
  const willCancel =
    subscriptionWillCancel(subscription) || scheduledEnd !== null;
  const pendingScheduleId = subscriptionScheduleId(subscription);
  const clearPendingChange = subscriptionPendingChangeCleared(
    subscription,
    previousAttributes,
    willCancel,
  );
  const trialEnd = subscriptionTrialEnd(subscription);
  const previousTrialEnd =
    typeof previousAttributes?.trial_end === "number"
      ? new Date(previousAttributes.trial_end * 1000)
      : null;
  const trialShortened =
    subscription.status === "trialing" &&
    trialEnd !== null &&
    previousTrialEnd !== null &&
    trialEnd < previousTrialEnd;
  const planItem = knownBillingPlanPriceItem(subscription.items.data);
  const planTier = planItem ? tierForKnownPlanPrice(planItem.price) : null;
  return {
    planItem,
    planTier,
    trialEnd: trialShortened ? trialEnd : null,
    target: eq(orgMetadata.stripeSubscriptionId, subscription.id),
    values: {
      ...(planTier
        ? { tier: planTier, stripeSubscriptionId: subscription.id }
        : {}),
      subscriptionStatus: subscription.status,
      cancelAtPeriodEnd: willCancel,
      updatedAt: nowDate(),
      ...(scheduledEnd ? { currentPeriodEnd: scheduledEnd } : {}),
      ...(scheduledEnd && pendingScheduleId
        ? {
            pendingSubscriptionScheduleId: pendingScheduleId,
            pendingSubscriptionTargetTier: CANCELED_SUBSCRIPTION_TARGET_TIER,
            pendingSubscriptionChangeAt: scheduledEnd,
          }
        : {}),
      ...(clearPendingChange
        ? {
            pendingSubscriptionScheduleId: null,
            pendingSubscriptionTargetTier: null,
            pendingSubscriptionChangeAt: null,
          }
        : {}),
      ...(trialShortened ? { currentPeriodEnd: trialEnd } : {}),
    },
  };
}

function legacyPlanEntitlement(
  args: LegacyPlanPublication,
  input: {
    readonly tier: BillingSubscriptionTier;
    readonly item: SubscriptionInput["items"]["data"][number];
  },
) {
  const metadata = retireMarketingMetadata(args.subscription.metadata ?? {});
  return {
    ...orgPlanEntitlementValues(
      {
        orgId: args.orgId,
        tier: input.tier,
        source: "stripe_subscription",
        status: args.subscription.status,
        stripeSubscriptionId: args.subscription.id,
        stripePriceId: input.item.price.id,
        currentPeriodStart: input.item.current_period_start
          ? new Date(input.item.current_period_start * 1000)
          : null,
        currentPeriodEnd: input.item.current_period_end
          ? new Date(input.item.current_period_end * 1000)
          : null,
        cancelAt: args.scheduledEnd,
        expiresAt: args.scheduledEnd,
        // The publication SQL applies live membership to this tier policy.
        showUsagePack: true,
      },
      {
        stripeSubscriptionId: args.subscription.id,
        sourceMetadata: metadata,
      },
    ),
    stripeProductId: null,
    metadataHash: null,
  };
}

const publishLegacyPlanSubscription$ = command(
  async (
    { set },
    args: LegacyPlanPublication,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = set(writeDb$);
    const prepared = legacyPlanPublication(args);
    // The wallet version and lot cohort must come from the same snapshot.
    // Grant/extension writers also update this wallet in their atomic operation.
    const snapshot = await db
      .select({
        rowVersion: sql`${orgMetadata}.xmin::text`.mapWith(pgTextDecoder),
        lotId: creditExpiresRecord.id,
      })
      .from(orgMetadata)
      .leftJoin(
        creditExpiresRecord,
        prepared.trialEnd
          ? trialShorteningWhere(args.orgId, prepared.trialEnd)
          : sql`false`,
      )
      .where(and(eq(orgMetadata.orgId, args.orgId), prepared.target));
    signal.throwIfAborted();
    const wallet = snapshot[0];
    if (!wallet) {
      return false;
    }
    const lotIds = snapshot.flatMap((row) => {
      return row.lotId === null ? [] : [row.lotId];
    });
    const publication = legacyPlanPublication(args);
    const published = db.$with("published_legacy_plan").as(
      db
        .update(orgMetadata)
        .set(publication.values)
        .where(
          and(
            eq(orgMetadata.orgId, args.orgId),
            prepared.target,
            eq(sql`${orgMetadata}.xmin::text`, wallet.rowVersion),
          ),
        )
        .returning({ orgId: orgMetadata.orgId }),
    );
    const entitlementInput =
      publication.planTier && publication.planItem
        ? legacyPlanSubscriptionEntitlementPublication(
            legacyPlanEntitlement(args, {
              tier: publication.planTier,
              item: publication.planItem,
            }),
            db.select({ orgId: published.orgId }).from(published).getSQL(),
            args.subscription.id,
          )
        : null;
    const entitlement = entitlementInput
      ? db.$with("published_legacy_entitlement").as(
          db
            .insert(orgPlanEntitlements)
            .select(entitlementInput.source)
            .onConflictDoUpdate({
              target: orgPlanEntitlements.orgId,
              set: entitlementInput.values,
            })
            .returning({ orgId: orgPlanEntitlements.orgId }),
        )
      : undefined;
    const shortened = publication.trialEnd
      ? db.$with("shortened_legacy_trial_lots").as(
          db
            .update(creditExpiresRecord)
            .set({ expiresAt: publication.trialEnd })
            .from(entitlement ?? published)
            .where(
              and(
                trialShorteningWhere(args.orgId, publication.trialEnd),
                legacyPlanTrialLotMembership(lotIds),
              ),
            )
            .returning({ id: creditExpiresRecord.id }),
        )
      : undefined;
    const applied = exists(
      db.select({ orgId: published.orgId }).from(published),
    );
    const target = exists(
      db
        .select({ orgId: orgMetadata.orgId })
        .from(orgMetadata)
        .where(and(eq(orgMetadata.orgId, args.orgId), prepared.target)),
    );
    const unprepared = publication.trialEnd
      ? unpreparedLegacyPlanTrialLots(args.orgId, publication.trialEnd, lotIds)
      : sql`false`;
    // A stale cohort aborts the whole statement, including every DML CTE.
    // This replaces the old post-wallet fresh snapshot with a natural xmin CAS.
    const outcome = await settle(
      db
        .with(
          published,
          ...(entitlement ? [entitlement] : []),
          ...(shortened ? [shortened] : []),
        )
        .select({
          applied: applied.mapWith(pgBooleanDecoder),
          guard: sql`1 / CASE
          WHEN ${applied} THEN CASE WHEN ${unprepared} THEN 0 ELSE 1 END
          WHEN ${target} THEN 0
          ELSE 1 END`.mapWith(pgIntegerDecoder),
        })
        .from(sql`(VALUES (1)) AS publication_outcome(value)`),
    );
    signal.throwIfAborted();
    if (!outcome.ok) {
      if (safeSqlStateCode(outcome.error) === "22012") {
        throw new Error(
          publication.trialEnd
            ? "Subscription credit lots changed during trial shortening"
            : "Subscription plan changed during publication",
        );
      }
      throw outcome.error;
    }
    const [result] = outcome.value;
    if (!result) {
      throw new Error("Subscription publication returned no outcome");
    }
    return result.applied;
  },
);

const handleSubscriptionUpdatedLegacy$ = command(
  async (
    { set },
    subscription: SubscriptionInput,
    previousAttributes: SubscriptionPreviousAttributes | undefined,
    signal: AbortSignal,
  ): Promise<readonly string[]> => {
    const db = set(writeDb$);
    const concurrencyOrgIds = await set(
      publishConcurrencySubscription$,
      subscription,
    );
    signal.throwIfAborted();
    if (!archivedSubscriptionHasSurvivingPlan(subscription)) {
      return concurrencyOrgIds;
    }
    const scheduledEnd = await subscriptionScheduledEnd(
      getStripeClient(),
      subscription,
    );
    signal.throwIfAborted();
    const input = { subscription, previousAttributes, scheduledEnd };
    const targets = await db
      .select({ orgId: orgMetadata.orgId })
      .from(orgMetadata)
      .where(legacyPlanPublication(input).target);
    signal.throwIfAborted();
    const planOrgIds: string[] = [];
    for (const target of targets) {
      if (
        await set(
          publishLegacyPlanSubscription$,
          { ...input, orgId: target.orgId },
          signal,
        )
      ) {
        planOrgIds.push(target.orgId);
      }
      signal.throwIfAborted();
    }
    return [...new Set([...concurrencyOrgIds, ...planOrgIds])];
  },
);

const handleSubscriptionUpdated$ = command(
  async (
    { set },
    subscription: SubscriptionInput,
    previousAttributes: SubscriptionPreviousAttributes | undefined,
    signal: AbortSignal,
  ): Promise<readonly string[]> => {
    if (!archivedSubscriptionHasSurvivingComponents(subscription)) {
      return [];
    }

    if (isArchivedBillingMetadata(subscription.metadata)) {
      const orgIds = await set(publishConcurrencySubscription$, subscription);
      signal.throwIfAborted();
      return orgIds;
    }
    const migrationOutcome = await set(
      handleUsagePackMigrationSubscriptionUpdated$,
      subscription,
      signal,
    );
    if (migrationOutcome.handled) {
      return migrationOutcome.orgId ? [migrationOutcome.orgId] : [];
    }
    const usagePackOutcome = await set(
      handleUsagePackSubscriptionUpdated$,
      subscription,
    );
    signal.throwIfAborted();
    const orgIds = await set(
      handleSubscriptionUpdatedLegacy$,
      usagePackOutcome.subscription ?? subscription,
      previousAttributes,
      signal,
    );
    signal.throwIfAborted();
    return [
      ...new Set([
        ...orgIds,
        ...(usagePackOutcome.orgId ? [usagePackOutcome.orgId] : []),
      ]),
    ];
  },
);

const handleSubscriptionScheduleReleased$ = command(
  async function handleSubscriptionScheduleReleased(
    { set },
    schedule: SubscriptionScheduleInput,
    releasedAt: Date,
  ): Promise<readonly string[]> {
    const db = set(writeDb$);
    const updatedAt = nowDate();
    const usagePackChanges = db.$with("released_usage_pack_changes").as(
      db
        .update(usagePackAllocationChanges)
        .set({
          status: "failed",
          failureReason: "scheduled_change_restored",
          completedAt: updatedAt,
          updatedAt,
        })
        .where(
          and(
            eq(usagePackAllocationChanges.status, "scheduled"),
            eq(usagePackAllocationChanges.stripeScheduleId, schedule.id),
            or(
              isNull(usagePackAllocationChanges.effectiveAt),
              gt(usagePackAllocationChanges.effectiveAt, releasedAt),
            ),
          ),
        )
        .returning({ orgId: usagePackAllocationChanges.orgId }),
    );
    const organizations = db.$with("released_billing_organizations").as(
      db
        .update(orgMetadata)
        .set({
          cancelAtPeriodEnd: false,
          pendingSubscriptionScheduleId: null,
          pendingSubscriptionTargetTier: null,
          pendingSubscriptionChangeAt: null,
          updatedAt,
        })
        .where(eq(orgMetadata.pendingSubscriptionScheduleId, schedule.id))
        .returning({ orgId: orgMetadata.orgId }),
    );
    const changedOrganizations = db
      .select({ orgId: usagePackChanges.orgId })
      .from(usagePackChanges)
      .unionAll(db.select({ orgId: organizations.orgId }).from(organizations))
      .as("released_organizations");
    // Keep writable CTEs at the statement's top level, outside UNION branches.
    const rows = await db
      .with(usagePackChanges, organizations)
      .select({ orgId: changedOrganizations.orgId })
      .from(changedOrganizations);
    const orgIds = [
      ...new Set(
        rows.map((row) => {
          return row.orgId;
        }),
      ),
    ];

    if (orgIds.length > 0) {
      L.debug(
        "subscription schedule released; cleared pending billing change",
        {
          scheduleId: schedule.id,
          orgIds,
        },
      );
    }
    return orgIds;
  },
);

function endedScheduleUpdateValues() {
  return {
    pendingSubscriptionScheduleId: null,
    pendingSubscriptionTargetTier: null,
    pendingSubscriptionChangeAt: null,
    updatedAt: nowDate(),
  };
}

function endedScheduleOrgIds(
  schedule: SubscriptionScheduleInput,
  rows: readonly { orgId: string }[],
): readonly string[] {
  if (rows.length > 0) {
    L.debug("subscription schedule ended; cleared pending billing change", {
      scheduleId: schedule.id,
      orgIds: rows.map((row) => {
        return row.orgId;
      }),
    });
  }
  return rows.map((row) => {
    return row.orgId;
  });
}

const handleSubscriptionScheduleEnded$ = command(
  async (
    { set },
    schedule: SubscriptionScheduleInput,
    canceled: boolean,
  ): Promise<readonly string[]> => {
    const db = set(writeDb$);
    const rows = await db
      .update(orgMetadata)
      .set(endedScheduleUpdateValues())
      .where(eq(orgMetadata.pendingSubscriptionScheduleId, schedule.id))
      .returning({ orgId: orgMetadata.orgId });
    const migrationOrgIds = canceled
      ? await set(retireCanceledUsagePackMigrations$, {
          scheduleId: schedule.id,
        })
      : [];
    return [
      ...new Set([...endedScheduleOrgIds(schedule, rows), ...migrationOrgIds]),
    ];
  },
);

const handleSubscriptionDeletedLegacy$ = command(
  async function handleSubscriptionDeletedLegacy(
    { set },
    subscription: SubscriptionDeletedInput,
  ): Promise<readonly string[]> {
    const db = set(writeDb$);

    const concurrencyRows = await db
      .update(orgConcurrencySubscriptions)
      .set({
        subscriptionStatus: "canceled",
        cancelAtPeriodEnd: false,
        currentPeriodEnd: nowDate(),
        updatedAt: concurrencySubscriptionUpdatedAt(nowDate()),
      })
      .where(
        eq(orgConcurrencySubscriptions.stripeSubscriptionId, subscription.id),
      )
      .returning({ orgId: orgConcurrencySubscriptions.orgId });

    if (!archivedSubscriptionHasSurvivingPlan(subscription)) {
      return concurrencyRows.map((row) => {
        return row.orgId;
      });
    }
    // Normal metadata and entitlement writes share this application timestamp.
    const planAt = nowDate();
    const projection = canceledPlanEntitlementProjection(
      retireMarketingMetadata(subscription.metadata ?? {}),
      planAt,
    );
    const canceledParent = db.$with("canceled_plan_parent").as(
      db
        .update(orgMetadata)
        .set({
          tier: CANCELED_SUBSCRIPTION_TARGET_TIER,
          subscriptionStatus: "canceled",
          stripeSubscriptionId: null,
          cancelAtPeriodEnd: false,
          currentPeriodEnd: null,
          pendingSubscriptionScheduleId: null,
          pendingSubscriptionTargetTier: null,
          pendingSubscriptionChangeAt: null,
          updatedAt: planAt,
        })
        .where(eq(orgMetadata.stripeSubscriptionId, subscription.id))
        .returning({ orgId: orgMetadata.orgId }),
    );
    const canceledEntitlements = db
      .$with("canceled_plan_entitlements", {})
      .as(
        canceledPlanEntitlementInsertSql(
          db
            .select({ orgId: canceledParent.orgId })
            .from(canceledParent)
            .getSQL(),
          projection,
        ),
      );
    let planRows = await db
      .with(canceledParent, canceledEntitlements)
      .select({ orgId: canceledParent.orgId })
      .from(canceledParent);

    // Replay retains the original later snapshots and unconditional upsert.
    if (planRows.length === 0) {
      const [owner] = await db
        .select({ orgId: orgPlanEntitlements.orgId })
        .from(orgPlanEntitlements)
        .where(eq(orgPlanEntitlements.stripeSubscriptionId, subscription.id))
        .limit(1);
      const persistedOrgId = owner?.orgId ?? null;
      const [persistedOrg] = persistedOrgId
        ? await db
            .select({
              tier: orgMetadata.tier,
              stripeSubscriptionId: orgMetadata.stripeSubscriptionId,
            })
            .from(orgMetadata)
            .where(eq(orgMetadata.orgId, persistedOrgId))
            .limit(1)
        : [];
      const replayedDowngradeOrgId =
        persistedOrg?.tier === CANCELED_SUBSCRIPTION_TARGET_TIER &&
        persistedOrg.stripeSubscriptionId === null
          ? persistedOrgId
          : null;
      if (replayedDowngradeOrgId) {
        const sourceMetadata = retireMarketingMetadata(
          subscription.metadata ?? {},
        );
        const values = orgPlanEntitlementValues(
          {
            orgId: replayedDowngradeOrgId,
            tier: CANCELED_SUBSCRIPTION_TARGET_TIER,
            source: "stripe_subscription",
            sourceMetadata: subscription.metadata ?? {},
          },
          { stripeSubscriptionId: null, sourceMetadata },
          nowDate(),
        );
        await db
          .insert(orgPlanEntitlements)
          .values(values)
          .onConflictDoUpdate({
            target: orgPlanEntitlements.orgId,
            set: canceledPlanEntitlementConflictValues(values),
          });
        planRows = [{ orgId: replayedDowngradeOrgId }];
      }
    }
    return [
      ...new Set([
        ...concurrencyRows.map((row) => {
          return row.orgId;
        }),
        ...planRows.map((row) => {
          return row.orgId;
        }),
      ]),
    ];
  },
);

const handleSubscriptionDeleted$ = command(
  async function handleSubscriptionDeleted(
    { set },
    subscription: SubscriptionDeletedInput,
  ): Promise<readonly string[]> {
    // Existing concurrency bindings, not an Allowance/Plan price overlap, own archive-root deletion.
    if (isArchivedBillingMetadata(subscription.metadata)) {
      return await set(handleSubscriptionDeletedLegacy$, subscription);
    }
    const usagePackOutcome = await set(
      handleUsagePackSubscriptionDeleted$,
      subscription,
    );
    const orgIds = await set(handleSubscriptionDeletedLegacy$, subscription);
    const migrationOrgIds = await set(retireCanceledUsagePackMigrations$, {
      subscriptionId: subscription.id,
    });
    return [
      ...new Set([
        ...orgIds,
        ...migrationOrgIds,
        ...(usagePackOutcome.orgId ? [usagePackOutcome.orgId] : []),
      ]),
    ];
  },
);

export interface StripeSubscriptionSnapshotReconciliation {
  readonly orgIds: readonly string[];
  readonly downgradedOrgIds: readonly string[];
  readonly paidInvoiceId: string | null;
}

async function latestPaidInvoiceForSubscription(
  subscription: StripeSubscription,
  signal: AbortSignal,
): Promise<StripeInvoice | null> {
  const latestInvoice = subscription.latest_invoice;
  if (
    latestInvoice &&
    typeof latestInvoice !== "string" &&
    latestInvoice.status === "paid"
  ) {
    return latestInvoice;
  }

  const page = await getStripeClient().invoices.list({
    subscription: subscription.id,
    status: "paid",
    limit: 1,
  });
  signal.throwIfAborted();
  return page.data[0] ?? null;
}

function reconciliationPreviousAttributes(
  subscription: StripeSubscription,
): SubscriptionPreviousAttributes {
  return {
    // A current-state reconciliation has no event delta. Supplying a previous
    // schedule marker lets the normal update path clear a pending change when
    // Stripe no longer has a cancellation or attached schedule.
    schedule: "billing-reconciliation",
    ...(subscription.status === "trialing" &&
    typeof subscription.trial_end === "number"
      ? { trial_end: subscription.trial_end + 1 }
      : {}),
  };
}

/**
 * Replays the idempotent Stripe webhook projections from a current
 * subscription snapshot. The billing cron uses this when delivery of any
 * subscription or paid-invoice webhook may have been missed.
 */
export const reconcileStripeSubscriptionSnapshot$ = command(
  async (
    { set },
    subscription: StripeSubscription,
    signal: AbortSignal,
  ): Promise<StripeSubscriptionSnapshotReconciliation> => {
    if (!archivedSubscriptionHasSurvivingComponents(subscription)) {
      return { orgIds: [], downgradedOrgIds: [], paidInvoiceId: null };
    }

    const terminal =
      subscription.status === "canceled" ||
      subscription.status === "ended" ||
      subscription.status === "incomplete_expired";
    if (terminal) {
      const downgradedOrgId = archivedSubscriptionHasSurvivingPlan(subscription)
        ? await set(paidPlanOrgIdForSubscriptionOwned$, subscription.id)
        : null;
      signal.throwIfAborted();
      const orgIds = await set(handleSubscriptionDeleted$, subscription);
      signal.throwIfAborted();
      return {
        orgIds,
        downgradedOrgIds: downgradedOrgId ? [downgradedOrgId] : [],
        paidInvoiceId: null,
      };
    }

    const orgIds = new Set<string>();
    // Bind an unrecorded main plan before projecting the current subscription snapshot.
    for (const orgId of await set(
      handleSubscriptionCreatedLegacy$,
      subscription,
    )) {
      orgIds.add(orgId);
    }
    signal.throwIfAborted();

    for (const orgId of await set(
      handleSubscriptionUpdated$,
      subscription,
      reconciliationPreviousAttributes(subscription),
      signal,
    )) {
      orgIds.add(orgId);
    }
    signal.throwIfAborted();

    const paidInvoice = await latestPaidInvoiceForSubscription(
      subscription,
      signal,
    );
    const invoiceOrgId = paidInvoice
      ? await set(handleInvoicePaid$, paidInvoice, signal)
      : null;
    signal.throwIfAborted();
    if (invoiceOrgId?.orgId) {
      orgIds.add(invoiceOrgId.orgId);
    }
    if (invoiceOrgId?.marketingRewardEventId) {
      waitUntil(
        set(
          refreshGetStartedTask$,
          invoiceOrgId.marketingRewardEventId,
          signal,
        ),
      );
    }

    return {
      orgIds: [...orgIds],
      downgradedOrgIds: [],
      paidInvoiceId: paidInvoice?.id ?? null,
    };
  },
);

/** Reconciles a locally referenced subscription that Stripe no longer has. */
export const reconcileMissingStripeSubscription$ = command(
  async function reconcileMissingStripeSubscription(
    { set },
    subscriptionId: string,
    signal: AbortSignal,
  ): Promise<StripeSubscriptionSnapshotReconciliation> {
    const downgradedOrgId = await set(
      paidPlanOrgIdForSubscriptionOwned$,
      subscriptionId,
    );
    signal.throwIfAborted();
    const orgIds = await set(handleSubscriptionDeleted$, {
      id: subscriptionId,
      metadata: {},
    });
    signal.throwIfAborted();
    return {
      orgIds,
      downgradedOrgIds: downgradedOrgId ? [downgradedOrgId] : [],
      paidInvoiceId: null,
    };
  },
);

const publishBillingChanges$ = command(
  async (
    { set },
    orgIds: ReadonlySet<string>,
    signal: AbortSignal,
  ): Promise<void> => {
    for (const orgId of orgIds) {
      await set(
        disableIneligibleWorkflowWebhookAutomationsForOrg$,
        { orgId },
        signal,
      );
      signal.throwIfAborted();
      // The entitlement change is already committed. The billing sweep retries
      // a pending Clerk update without replaying successful billing side effects.
      const sync = await settle(
        set(syncOrgMemberLimit$, orgId, signal),
        signal,
      );
      if (!sync.ok) {
        L.warn("Clerk membership limit update pending", {
          orgId,
          error: sync.error,
        });
      }
      signal.throwIfAborted();
      await set(publishBillingChangedForOrg$, orgId);
      signal.throwIfAborted();
    }
  },
);

export const reconcilePaidStripeCheckoutSession$ = command(
  async (
    { set },
    input: {
      readonly session: StripeCheckoutSession;
      readonly paidAt: Date;
    },
    signal: AbortSignal,
  ): Promise<readonly string[]> => {
    if (
      !isCurrentStripePreviewMetadata(input.session.metadata) ||
      isArchivedBillingMetadata(input.session.metadata)
    ) {
      return [];
    }

    const result = await set(
      handlePaidCheckoutSession$,
      input.session,
      input.paidAt,
      signal,
    );
    signal.throwIfAborted();

    if (result.marketingRewardEventId) {
      waitUntil(
        set(refreshGetStartedTask$, result.marketingRewardEventId, signal),
      );
    }
    const orgIds = new Set(result.orgIds);
    if (result.drainOrgId) {
      orgIds.add(result.drainOrgId);
    }
    await set(publishBillingChanges$, orgIds, signal);
    if (result.drainOrgId) {
      waitUntil(
        set(
          pickOrgQueuedChatThreads$,
          { orgId: result.drainOrgId },
          new AbortController().signal,
        ),
      );
    }
    return [...orgIds];
  },
);

export const reconcilePaidStripeInvoice$ = command(
  async (
    { set },
    invoice: StripeInvoice,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const result = await set(handleInvoicePaid$, invoice, signal);
    const { orgId } = result;
    if (result.marketingRewardEventId) {
      waitUntil(
        set(refreshGetStartedTask$, result.marketingRewardEventId, signal),
      );
    }
    signal.throwIfAborted();
    if (!orgId) {
      return null;
    }

    await set(publishBillingChanges$, new Set([orgId]), signal);
    waitUntil(
      set(pickOrgQueuedChatThreads$, { orgId }, new AbortController().signal),
    );
    return orgId;
  },
);

function logIgnoredStripeBillingEvent(event: StripeWebhookEvent): void {
  L.debug("ignoring Stripe event outside the active billing scope", {
    type: event.type,
    id: event.id,
  });
}

function isTaskOfferWebhook(
  event: StripeWebhookEvent,
): event is InvoiceWebhook & {
  kind: Exclude<InvoiceWebhook["kind"], "invoice.paid">;
} {
  switch (event.kind) {
    case "invoice.created":
    case "invoice.updated":
    case "invoice.finalized":
    case "invoice.deleted":
    case "invoice.voided":
    case "invoice.marked_uncollectible": {
      return true;
    }
    default: {
      return false;
    }
  }
}

export const handleStripeWebhookEvent$ = command(
  async (
    { set },
    event: StripeWebhookEvent,
    signal: AbortSignal,
  ): Promise<void> => {
    let drainOrgId: string | null = null;
    let marketingRewardEventId: string | undefined;
    const billingChangedOrgIds = new Set<string>();
    L.debug("stripe webhook received", { type: event.type, id: event.id });

    if (!shouldHandleStripeBillingEvent(event)) {
      return logIgnoredStripeBillingEvent(event);
    }

    if (isTaskOfferWebhook(event)) {
      return await set(projectTaskInvoiceOffer$, event, signal);
    }
    switch (event.kind) {
      case "payment_intent.succeeded": {
        const usagePackInvitation = await set(
          handleUsagePackInvitationPaymentIntentSucceeded$,
          event.object,
          new Date(event.created * 1000),
          signal,
        );
        signal.throwIfAborted();
        marketingRewardEventId = usagePackInvitation.marketingRewardEventId;
        if (usagePackInvitation.handled) {
          if (usagePackInvitation.orgId) {
            billingChangedOrgIds.add(usagePackInvitation.orgId);
          }
          break;
        }
        await handlePaymentIntentSucceeded(event.object);
        signal.throwIfAborted();
        break;
      }
      case "checkout.session.paid": {
        const result = await set(
          handlePaidCheckoutSession$,
          event.object,
          new Date(event.created * 1000),
          signal,
        );
        signal.throwIfAborted();
        marketingRewardEventId = result.marketingRewardEventId;
        drainOrgId = result.drainOrgId;
        addBillingChangedOrgIds(billingChangedOrgIds, result.orgIds);
        break;
      }
      case "checkout.session.failed": {
        await set(
          handleUsagePackInvitationCheckoutFailed$,
          event.object,
          signal,
        );
        break;
      }
      case "invoice.paid": {
        const result = await set(
          handlePaidInvoiceWebhook$,
          event.object,
          signal,
        );
        drainOrgId = result.orgId;
        marketingRewardEventId = result.marketingRewardEventId;
        if (drainOrgId) {
          billingChangedOrgIds.add(drainOrgId);
        }
        break;
      }
      case "customer.subscription.created":
      case "customer.subscription.deleted": {
        const orgIds =
          event.kind === "customer.subscription.created"
            ? await set(handleSubscriptionCreated$, event.object)
            : await set(handleSubscriptionDeleted$, event.object);
        signal.throwIfAborted();
        addBillingChangedOrgIds(billingChangedOrgIds, orgIds);
        break;
      }
      case "customer.subscription.updated": {
        const orgIds = await set(
          handleSubscriptionUpdated$,
          event.object,
          event.previousAttributes,
          signal,
        );
        signal.throwIfAborted();
        addBillingChangedOrgIds(billingChangedOrgIds, orgIds);
        break;
      }
      case "subscription_schedule.released": {
        const orgIds = await set(
          handleSubscriptionScheduleReleased$,
          event.object,
          new Date(event.created * 1000),
        );
        signal.throwIfAborted();
        addBillingChangedOrgIds(billingChangedOrgIds, orgIds);
        break;
      }
      case "subscription_schedule.ended": {
        const orgIds = await set(
          handleSubscriptionScheduleEnded$,
          event.object,
          event.type === "subscription_schedule.canceled",
        );
        signal.throwIfAborted();
        addBillingChangedOrgIds(billingChangedOrgIds, orgIds);
        break;
      }
      default: {
        L.debug("ignoring unhandled Stripe event", { type: event.type });
      }
    }

    signal.throwIfAborted();
    if (marketingRewardEventId) {
      waitUntil(set(refreshGetStartedTask$, marketingRewardEventId, signal));
    }
    await set(publishBillingChanges$, billingChangedOrgIds, signal);

    if (drainOrgId) {
      const queueSignal = new AbortController().signal;
      waitUntil(
        set(pickOrgQueuedChatThreads$, { orgId: drainOrgId }, queueSignal),
      );
    }
  },
);

const paidPlanOrgIdForSubscriptionOwned$ = command(
  async function paidPlanOrgIdForSubscriptionOwned(
    { get },
    subscriptionId: string,
  ): Promise<string | null> {
    const db = get(db$);

    const [row] = await db
      .select({ orgId: orgMetadata.orgId, tier: orgMetadata.tier })
      .from(orgMetadata)
      .where(eq(orgMetadata.stripeSubscriptionId, subscriptionId))
      .limit(1);
    return row && (row.tier === "pro" || row.tier === "team")
      ? row.orgId
      : null;
  },
);
