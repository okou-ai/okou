import { expireOrgCreditsAt$ } from "./org-credit-expiration.service";
import { cancelEmptyUsagePackSubscription$ } from "./billing-downgrade.service";
import type { OrgTier } from "@okouai/api-contracts/contracts/orgs";
import { orgConcurrencySubscriptions } from "@okouai/db/schema/org-concurrency-subscription";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import {
  usagePackAllocations,
  usagePackSubscriptions,
} from "@okouai/db/schema/usage-pack-subscription";
import { command } from "ccstate";
import {
  and,
  eq,
  exists,
  inArray,
  isNotNull,
  isNull,
  lte,
  ne,
  notInArray,
  or,
  sql,
  type SQL,
} from "drizzle-orm";
import { union, type PgUpdateSetSource } from "drizzle-orm/pg-core";

import { pgTextDecoder } from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { db$, writeDb$, type Db } from "../external/db";
import {
  getStripeClient,
  isStripeResourceMissingError,
  listAllStripeSubscriptions,
  listUndeliveredStripePaidCheckoutSessions,
  listUndeliveredStripePaidInvoices,
  type StripeInvoice,
  type StripeSubscription,
  type StripeSubscriptionListStatus,
} from "../external/stripe-client";
import { settle } from "../utils";
import {
  CONCURRENCY_SUBSCRIPTION_PAYMENT_FAILED_STATUSES,
  concurrencySubscriptionPeriodEnd,
  concurrencySubscriptionRowVersionWhere,
  concurrencySubscriptionSlots,
  findConcurrencySubscriptionItem,
} from "./org-concurrency-entitlements.service";
import {
  orgPlanEntitlementValues,
  resolveStripeSubscriptionSnapshot,
  type UpsertOrgPlanEntitlementArgs,
} from "./org-plan-entitlements.service";
import {
  knownBillingPlanPeriodEnd,
  knownBillingPlanPriceItem,
  tierForKnownPlanPrice,
} from "./billing-checkout.service";
import {
  stripeSubscriptionCancelAt,
  stripeSubscriptionWillEnd,
} from "./stripe-billing-helpers";
import {
  MANAGED_USAGE_PACK_ALLOCATION_STATUSES,
  reconcileUsagePackSubscriptions$,
  TERMINAL_USAGE_PACK_SUBSCRIPTION_STATUSES,
} from "./usage-pack-subscription.service";
import { reconcileUsagePackCreditRefunds$ } from "./usage-pack-credit-refund.service";
import { reconcileUsagePackInvitationPurchases$ } from "./usage-pack-invitation-purchase.service";
import { syncUsagePackSubscriptionConfigurations$ } from "./usage-pack-allocation-change.service";
import { reconcileUsagePackSubscriptionMigrations$ } from "./usage-pack-subscription-migration.service";
import { disableIneligibleWorkflowWebhookAutomationsForOrg$ } from "./workflow-webhook-automation-entitlement.service";
import { isCurrentStripePreviewMetadata } from "./stripe-preview-metadata.service";
import {
  reconcileMissingStripeSubscription$,
  reconcilePaidStripeCheckoutSession$,
  reconcilePaidStripeInvoice$,
  reconcileStripeSubscriptionSnapshot$,
} from "./webhooks-stripe.service";
import { concurrencySubscriptionUpdatedAt } from "./concurrency-subscription-write";
import { stripePlanEntitlementInsertSql } from "./subscription-plan-projection";
import { canceledPlanEntitlementInsertSql } from "./subscription-deletion-projection";
import {
  archivedSubscriptionHasSurvivingComponents,
  archivedSubscriptionHasSurvivingPlan,
} from "./archived-billing-components";

const L = logger("CronBillingEntitlements");
const PAID_TIERS = ["pro", "team"] as const;
const ENTITLEMENT_PERIOD_REFRESH_STATUSES = ["active", "trialing"] as const;
const PAYMENT_FAILED_SUBSCRIPTION_STATUSES = ["past_due", "unpaid"] as const;
const PAYMENT_FAILURE_DOWNGRADE_GRACE_MS = 24 * 60 * 60 * 1000;
const INVOICE_GRANT_STATUSES = ["atom_grant", "invoice_grant"] as const;
const CANCELED_SUBSCRIPTION_TARGET_TIER = "limited-free-1";
const DISCOVERABLE_STRIPE_SUBSCRIPTION_STATUSES = [
  "active",
  "trialing",
  "past_due",
  "unpaid",
  "paused",
  "incomplete",
] as const satisfies readonly StripeSubscriptionListStatus[];
const TERMINAL_LOCAL_SUBSCRIPTION_STATUSES = [
  "canceled",
  "incomplete_expired",
  "invalid",
] as const;

interface SubscriptionInput {
  readonly id: string;
  readonly status: string;
  readonly metadata?: Record<string, string> | null;
  readonly cancel_at?: number | null;
  readonly cancel_at_period_end: boolean;
  readonly items: {
    readonly data: readonly {
      readonly id?: string;
      readonly price: {
        readonly id: string;
        readonly product?: string | { readonly id: string } | null;
      };
      readonly quantity?: number | null;
      readonly current_period_end?: number | null;
    }[];
  };
}

interface BillingCandidate {
  readonly orgId: string;
  readonly stripeSubscriptionId: string | null;
}

interface StripeBillingCandidate {
  readonly orgId: string;
  readonly stripeSubscriptionId: string;
}

interface AtomGrantCandidate {
  readonly orgId: string;
}

interface ConcurrencyCandidate {
  readonly orgId: string;
  readonly stripeSubscriptionId: string;
  readonly cancelAtPeriodEnd: boolean;
  readonly updatedAtText: string;
  readonly rowVersion: string;
}

interface UsagePackMigrationReconciliation {
  readonly reconciled: number;
  readonly orgIds: readonly string[];
}

function logUsagePackMigrationReconciliation(
  reconciliation: UsagePackMigrationReconciliation,
): void {
  if (reconciliation.reconciled > 0) {
    L.warn("usage pack subscription migrations reconciled from Stripe", {
      count: reconciliation.reconciled,
      orgIds: reconciliation.orgIds.slice(0, 10),
    });
  }
}

interface ReconcileCandidateRows {
  readonly candidates: readonly BillingCandidate[];
  readonly atomGrantCandidates: readonly AtomGrantCandidate[];
  readonly concurrencyCandidates: readonly ConcurrencyCandidate[];
}

interface ReconcileBillingContext {
  readonly stripe: ReturnType<typeof getStripeClient>;
  readonly now: Date;
  readonly staleBefore: Date;
}

interface ReconciledCandidateRows {
  readonly downgradedOrgIds: readonly string[];
  readonly expiredConcurrencyIds: readonly string[];
}

interface StripeSubscriptionDiscovery {
  readonly subscriptions: readonly StripeSubscription[];
  readonly missingSubscriptionIds: readonly string[];
}

function stripeSubscriptionIsDiscoverable(
  subscription: StripeSubscription,
): boolean {
  return DISCOVERABLE_STRIPE_SUBSCRIPTION_STATUSES.includes(
    subscription.status as (typeof DISCOVERABLE_STRIPE_SUBSCRIPTION_STATUSES)[number],
  );
}

function stripeSubscriptionLooksBillingRelated(
  subscription: StripeSubscription,
): boolean {
  return (
    archivedSubscriptionHasSurvivingComponents(subscription) &&
    (Boolean(subscription.metadata?.orgId) ||
      knownBillingPlanPriceItem(subscription.items.data) !== undefined)
  );
}

async function listStripeSubscriptionPages(
  stripe: ReturnType<typeof getStripeClient>,
  params: {
    readonly status: StripeSubscriptionListStatus;
  },
  signal: AbortSignal,
): Promise<readonly StripeSubscription[]> {
  return await listAllStripeSubscriptions(
    stripe,
    {
      ...params,
      expand: ["data.latest_invoice"],
    },
    signal,
  );
}

const loadKnownStripeSubscriptionIds$ = command(
  async function loadKnownStripeSubscriptionIds({
    get,
  }): Promise<readonly string[]> {
    const db = get(db$);
    const rows = await union(
      db
        .select({ subscriptionId: orgMetadata.stripeSubscriptionId })
        .from(orgMetadata)
        .where(
          and(
            isNotNull(orgMetadata.stripeSubscriptionId),
            ne(orgMetadata.stripeSubscriptionId, ""),
          ),
        ),
      db
        .select({
          subscriptionId: orgConcurrencySubscriptions.stripeSubscriptionId,
        })
        .from(orgConcurrencySubscriptions)
        .where(
          or(
            isNull(orgConcurrencySubscriptions.subscriptionStatus),
            notInArray(orgConcurrencySubscriptions.subscriptionStatus, [
              ...TERMINAL_LOCAL_SUBSCRIPTION_STATUSES,
            ]),
          ),
        ),
      db
        .select({
          subscriptionId: usagePackSubscriptions.stripeSubscriptionId,
        })
        .from(usagePackSubscriptions)
        .where(
          and(
            isNotNull(usagePackSubscriptions.stripeSubscriptionId),
            ne(usagePackSubscriptions.stripeSubscriptionId, ""),
            notInArray(usagePackSubscriptions.subscriptionStatus, [
              ...TERMINAL_LOCAL_SUBSCRIPTION_STATUSES,
            ]),
          ),
        ),
    );
    return rows.flatMap((row) => {
      return row.subscriptionId ? [row.subscriptionId] : [];
    });
  },
);

const discoverStripeSubscriptions$ = command(
  async function discoverStripeSubscriptions(
    { set },
    stripe: ReturnType<typeof getStripeClient>,
    signal: AbortSignal,
  ): Promise<StripeSubscriptionDiscovery> {
    const discovered = new Map<string, StripeSubscription>();
    signal.throwIfAborted();
    const listedSubscriptions = (
      await Promise.all(
        DISCOVERABLE_STRIPE_SUBSCRIPTION_STATUSES.map(async (status) => {
          return await listStripeSubscriptionPages(stripe, { status }, signal);
        }),
      )
    ).flat();
    signal.throwIfAborted();

    for (const subscription of listedSubscriptions) {
      if (
        stripeSubscriptionIsDiscoverable(subscription) &&
        isCurrentStripePreviewMetadata(subscription.metadata) &&
        stripeSubscriptionLooksBillingRelated(subscription)
      ) {
        discovered.set(subscription.id, subscription);
      }
    }

    const knownSubscriptionIds = await set(loadKnownStripeSubscriptionIds$);
    signal.throwIfAborted();
    const missingSubscriptionIds: string[] = [];
    for (const subscriptionId of knownSubscriptionIds) {
      if (discovered.has(subscriptionId)) {
        continue;
      }
      const retrieved = await settle(
        stripe.subscriptions.retrieve(subscriptionId, {
          expand: ["latest_invoice"],
        }),
      );
      signal.throwIfAborted();
      if (retrieved.ok) {
        discovered.set(retrieved.value.id, retrieved.value);
      } else if (isStripeResourceMissingError(retrieved.error)) {
        missingSubscriptionIds.push(subscriptionId);
      } else {
        L.warn("Stripe subscription retrieval failed during discovery", {
          subscriptionId,
          error: retrieved.error,
        });
      }
    }

    return {
      subscriptions: [...discovered.values()],
      missingSubscriptionIds,
    };
  },
);

const reconcileStripeSubscriptionSnapshots$ = command(
  async ({ set }, signal: AbortSignal): Promise<readonly string[]> => {
    const stripe = getStripeClient();
    const discovery = await set(discoverStripeSubscriptions$, stripe, signal);
    const downgradedOrgIds: string[] = [];

    for (const subscription of discovery.subscriptions) {
      const result = await settle(
        set(reconcileStripeSubscriptionSnapshot$, subscription, signal),
        signal,
      );
      if (!result.ok) {
        L.warn("Stripe subscription snapshot reconciliation failed", {
          subscriptionId: subscription.id,
          status: subscription.status,
          error: result.error,
        });
        continue;
      }
      if (result.value) {
        downgradedOrgIds.push(result.value);
      }
    }
    for (const subscriptionId of discovery.missingSubscriptionIds) {
      const result = await settle(
        set(reconcileMissingStripeSubscription$, subscriptionId, signal),
        signal,
      );
      if (!result.ok) {
        L.warn("missing Stripe subscription reconciliation failed", {
          subscriptionId,
          error: result.error,
        });
        continue;
      }
      if (result.value) {
        downgradedOrgIds.push(result.value);
      }
    }

    return downgradedOrgIds;
  },
);

function paidInvoiceBelongsToCurrentEnvironment(
  invoice: StripeInvoice,
): boolean {
  return [
    invoice.metadata,
    invoice.parent?.subscription_details?.metadata,
  ].some((metadata) => {
    return isCurrentStripePreviewMetadata(metadata);
  });
}

export const reconcileUndeliveredStripePaidCheckoutSessions$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    const events = await listUndeliveredStripePaidCheckoutSessions(signal);
    const orgIds = new Set<string>();
    let replayed = 0;
    let failed = 0;
    for (const event of events) {
      const result = await settle(
        set(
          reconcilePaidStripeCheckoutSession$,
          {
            session: event.session,
            paidAt: new Date(event.created * 1000),
          },
          signal,
        ),
        signal,
      );
      if (!result.ok) {
        failed += 1;
        L.warn("undelivered Stripe paid Checkout reconciliation failed", {
          eventId: event.eventId,
          eventType: event.eventType,
          sessionId: event.session.id,
          error: result.error,
        });
        continue;
      }
      replayed += 1;
      for (const orgId of result.value) {
        orgIds.add(orgId);
      }
    }
    if (events.length > 0) {
      L.warn("undelivered Stripe paid Checkouts reconciled", {
        discovered: events.length,
        replayed,
        failed,
        orgs: orgIds.size,
      });
    }
  },
);

export const reconcileUndeliveredStripePaidInvoices$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    const events = await listUndeliveredStripePaidInvoices(signal);
    for (const event of events) {
      if (!paidInvoiceBelongsToCurrentEnvironment(event.invoice)) {
        continue;
      }
      const result = await settle(
        set(reconcilePaidStripeInvoice$, event.invoice, signal),
        signal,
      );
      if (!result.ok) {
        L.warn("undelivered Stripe paid invoice reconciliation failed", {
          eventId: event.eventId,
          invoiceId: event.invoice.id,
          error: result.error,
        });
      }
    }
  },
);

function subscriptionScheduledEnd(
  subscription: SubscriptionInput,
): Date | null {
  return (
    stripeSubscriptionCancelAt(subscription) ??
    knownBillingPlanPeriodEnd(subscription.items.data)
  );
}

function subscriptionCanRefreshPaidThrough(
  subscription: SubscriptionInput,
): boolean {
  return ENTITLEMENT_PERIOD_REFRESH_STATUSES.includes(
    subscription.status as (typeof ENTITLEMENT_PERIOD_REFRESH_STATUSES)[number],
  );
}

function subscriptionIsPaymentFailed(subscription: SubscriptionInput): boolean {
  return PAYMENT_FAILED_SUBSCRIPTION_STATUSES.includes(
    subscription.status as (typeof PAYMENT_FAILED_SUBSCRIPTION_STATUSES)[number],
  );
}

function stripeSubscriptionPlanSnapshotArgs(args: {
  readonly orgId: string;
  readonly tier: OrgTier;
  readonly subscription: SubscriptionInput;
  readonly stripeSubscriptionId: string | null;
  readonly stripePriceId?: string | null;
  readonly status?: string;
}): UpsertOrgPlanEntitlementArgs & {
  readonly stripeSubscriptionId: string | null;
} {
  const scheduledEnd = subscriptionScheduledEnd(args.subscription);
  const cancelAt = stripeSubscriptionWillEnd(args.subscription)
    ? scheduledEnd
    : null;
  return {
    orgId: args.orgId,
    tier: args.tier,
    source: "stripe_subscription",
    status: args.status,
    stripeSubscriptionId: args.stripeSubscriptionId,
    stripePriceId: args.stripePriceId ?? null,
    currentPeriodEnd: scheduledEnd,
    cancelAt,
    expiresAt: cancelAt,
    showUsagePack: false,
    sourceMetadata: args.subscription.metadata ?? {},
  };
}

function showUsagePackForPlanSnapshot(
  db: Db,
  tier: OrgTier,
  candidate: StripeBillingCandidate,
) {
  if (tier !== "pro" && tier !== "team") {
    return sql`false`;
  }
  return exists(
    db
      .select({ id: usagePackAllocations.id })
      .from(usagePackSubscriptions)
      .innerJoin(
        usagePackAllocations,
        eq(
          usagePackAllocations.usagePackSubscriptionId,
          usagePackSubscriptions.id,
        ),
      )
      .where(
        and(
          eq(usagePackSubscriptions.orgId, candidate.orgId),
          eq(
            usagePackSubscriptions.stripeSubscriptionId,
            candidate.stripeSubscriptionId,
          ),
          notInArray(usagePackSubscriptions.subscriptionStatus, [
            ...TERMINAL_USAGE_PACK_SUBSCRIPTION_STATUSES,
          ]),
          inArray(usagePackAllocations.status, [
            ...MANAGED_USAGE_PACK_ALLOCATION_STATUSES,
          ]),
        ),
      )
      .limit(1),
  );
}

function stripePlanSnapshotProjectionCte(
  db: Db,
  args: {
    readonly cteName: string;
    readonly parentOrgIds: SQL;
    readonly candidate: StripeBillingCandidate;
    readonly tier: OrgTier;
    readonly subscription: SubscriptionInput;
    readonly stripePriceId?: string | null;
    readonly status?: string;
    readonly includeShowUsagePack?: boolean;
    readonly at?: Date;
  },
) {
  const entitlementArgs = stripeSubscriptionPlanSnapshotArgs({
    orgId: args.candidate.orgId,
    tier: args.tier,
    subscription: args.subscription,
    stripeSubscriptionId: args.candidate.stripeSubscriptionId,
    stripePriceId: args.stripePriceId,
    status: args.status,
  });
  const values = orgPlanEntitlementValues(
    entitlementArgs,
    resolveStripeSubscriptionSnapshot(entitlementArgs),
    args.at,
  );
  return db
    .$with(args.cteName, {})
    .as(
      stripePlanEntitlementInsertSql(
        args.parentOrgIds,
        values,
        args.includeShowUsagePack
          ? showUsagePackForPlanSnapshot(db, args.tier, args.candidate)
          : undefined,
      ),
    );
}

function canceledPlanSnapshotProjectionCte(
  db: Db,
  cteName: string,
  parentOrgIds: SQL,
  entitlementArgs: UpsertOrgPlanEntitlementArgs,
) {
  const values = orgPlanEntitlementValues(
    entitlementArgs,
    resolveStripeSubscriptionSnapshot(entitlementArgs),
  );
  return db
    .$with(cteName, {})
    .as(canceledPlanEntitlementInsertSql(parentOrgIds, values));
}

interface SyncedBillingFields {
  readonly subscriptionStatus: string;
  readonly cancelAtPeriodEnd: boolean;
  readonly updatedAt: Date;
  readonly currentPeriodEnd?: Date;
}

function currentBillingCandidateWhere(candidate: StripeBillingCandidate) {
  return and(
    eq(orgMetadata.orgId, candidate.orgId),
    eq(orgMetadata.stripeSubscriptionId, candidate.stripeSubscriptionId),
    inArray(orgMetadata.tier, PAID_TIERS),
    inArray(orgMetadata.subscriptionStatus, [
      ...PAYMENT_FAILED_SUBSCRIPTION_STATUSES,
    ]),
  );
}

const reconcileCanceledBillingCandidate$ = command(
  async function reconcileCanceledBillingCandidate(
    { set },
    context: ReconcileBillingContext,
    candidate: StripeBillingCandidate,
    subscription: SubscriptionInput,
    signal: AbortSignal,
  ): Promise<string[]> {
    const { now } = context;
    const db = set(writeDb$);
    const changed = db.$with("reconciled_canceled_organization").as(
      db
        .update(orgMetadata)
        .set({
          tier: CANCELED_SUBSCRIPTION_TARGET_TIER,
          subscriptionStatus: "canceled",
          stripeSubscriptionId: null,
          cancelAtPeriodEnd: false,
          currentPeriodEnd: null,
          updatedAt: now,
        })
        .where(currentBillingCandidateWhere(candidate))
        .returning({ orgId: orgMetadata.orgId }),
    );
    // A stale candidate returns no identity, so it cannot change entitlements.
    // The capability upsert and organization transition commit or fail together.
    const projected = canceledPlanSnapshotProjectionCte(
      db,
      "reconciled_canceled_plan",
      db.select({ orgId: changed.orgId }).from(changed).getSQL(),
      {
        orgId: candidate.orgId,
        tier: CANCELED_SUBSCRIPTION_TARGET_TIER,
        source: "stripe_subscription",
        sourceMetadata: subscription.metadata ?? {},
      },
    );
    const rows = await db.with(changed, projected).select().from(changed);
    signal.throwIfAborted();

    return rows.map((row) => {
      return row.orgId;
    });
  },
);

const refreshRecoveredBillingCandidate$ = command(
  async function refreshRecoveredBillingCandidate(
    { set },
    candidate: StripeBillingCandidate,
    subscription: SubscriptionInput,
    syncedFields: SyncedBillingFields,
    signal: AbortSignal,
  ): Promise<void> {
    const db = set(writeDb$);
    const planItem = knownBillingPlanPriceItem(subscription.items.data);
    const priceId = planItem?.price.id;
    const tier = planItem
      ? (tierForKnownPlanPrice(planItem.price) ?? undefined)
      : undefined;

    const changed = db.$with("recovered_billing_organization").as(
      db
        .update(orgMetadata)
        .set({
          ...syncedFields,
          ...(tier ? { tier } : {}),
        })
        .where(currentBillingCandidateWhere(candidate))
        .returning({
          orgId: orgMetadata.orgId,
        }),
    );
    if (!tier) {
      await db.with(changed).select().from(changed);
      signal.throwIfAborted();
      return;
    }
    const projected = stripePlanSnapshotProjectionCte(db, {
      cteName: "refreshed_recovered_plan",
      parentOrgIds: db.select({ orgId: changed.orgId }).from(changed).getSQL(),
      candidate,
      tier,
      subscription,
      stripePriceId: priceId,
      status: subscription.status,
      includeShowUsagePack: true,
    });
    await db.with(changed, projected).select().from(changed);
    signal.throwIfAborted();
  },
);

const refreshPaymentFailedPaidThroughCandidate$ = command(
  async function refreshPaymentFailedPaidThroughCandidate(
    { set },
    candidate: StripeBillingCandidate,
    subscription: SubscriptionInput,
    syncedFields: SyncedBillingFields,
    signal: AbortSignal,
  ): Promise<void> {
    const db = set(writeDb$);
    const changed = db.$with("refreshed_payment_failed_organization").as(
      db
        .update(orgMetadata)
        .set(syncedFields)
        .where(currentBillingCandidateWhere(candidate))
        .returning({
          orgId: orgMetadata.orgId,
          tier: orgMetadata.tier,
        }),
    );
    const priceId =
      knownBillingPlanPriceItem(subscription.items.data)?.price.id ?? null;
    const at = nowDate();
    const projections = PAID_TIERS.map((tier) => {
      return stripePlanSnapshotProjectionCte(db, {
        cteName: `refreshed_payment_failed_${tier}_plan`,
        parentOrgIds: db
          .select({ orgId: changed.orgId })
          .from(changed)
          .where(eq(changed.tier, tier))
          .getSQL(),
        candidate,
        tier,
        subscription,
        stripePriceId: priceId,
        status: subscription.status,
        includeShowUsagePack: true,
        at,
      });
    });
    // The UPDATE returns at most one paid tier: exactly one projection can write.
    // Stale candidates return no identity; all writes share one snapshot/commit.
    await db
      .with(changed, ...projections)
      .select()
      .from(changed);
    signal.throwIfAborted();
  },
);

const downgradePaymentFailedBillingCandidate$ = command(
  async function downgradePaymentFailedBillingCandidate(
    { set },
    candidate: StripeBillingCandidate,
    subscription: SubscriptionInput,
    syncedFields: SyncedBillingFields,
    signal: AbortSignal,
  ): Promise<string[]> {
    const db = set(writeDb$);
    const changed = db.$with("downgraded_payment_failed_organization").as(
      db
        .update(orgMetadata)
        .set({
          tier: CANCELED_SUBSCRIPTION_TARGET_TIER,
          ...syncedFields,
        })
        .where(currentBillingCandidateWhere(candidate))
        .returning({ orgId: orgMetadata.orgId }),
    );
    // A stale candidate cannot publish capabilities. Both writes share one
    // snapshot and commit, including the subscription's duplicate-owner decision.
    const projected = stripePlanSnapshotProjectionCte(db, {
      cteName: "downgraded_payment_failed_plan",
      parentOrgIds: db.select({ orgId: changed.orgId }).from(changed).getSQL(),
      candidate,
      tier: CANCELED_SUBSCRIPTION_TARGET_TIER,
      subscription,
      stripePriceId:
        knownBillingPlanPriceItem(subscription.items.data)?.price.id ?? null,
    });
    const rows = await db.with(changed, projected).select().from(changed);
    signal.throwIfAborted();
    return rows.map((row) => {
      return row.orgId;
    });
  },
);

const reconcileBillingCandidate$ = command(
  async function reconcileBillingCandidate(
    { set },
    context: ReconcileBillingContext,
    candidate: BillingCandidate,
    signal: AbortSignal,
  ): Promise<string[]> {
    const { stripe, now, staleBefore } = context;
    if (!candidate.stripeSubscriptionId) {
      return [];
    }
    const stripeCandidate: StripeBillingCandidate = {
      orgId: candidate.orgId,
      stripeSubscriptionId: candidate.stripeSubscriptionId,
    };

    const subscription = (await stripe.subscriptions.retrieve(
      stripeCandidate.stripeSubscriptionId,
    )) as SubscriptionInput;
    signal.throwIfAborted();

    if (!archivedSubscriptionHasSurvivingPlan(subscription)) {
      return [];
    }
    const stripePeriodEnd = knownBillingPlanPeriodEnd(subscription.items.data);
    const scheduledEnd = subscriptionScheduledEnd(subscription);
    const syncedFields = {
      subscriptionStatus: subscription.status,
      cancelAtPeriodEnd: stripeSubscriptionWillEnd(subscription),
      updatedAt: now,
      ...(scheduledEnd ? { currentPeriodEnd: scheduledEnd } : {}),
    };

    if (subscription.status === "canceled") {
      return await set(
        reconcileCanceledBillingCandidate$,
        context,
        stripeCandidate,
        subscription,
        signal,
      );
    }

    if (!subscriptionIsPaymentFailed(subscription)) {
      if (!subscriptionCanRefreshPaidThrough(subscription)) {
        L.warn(
          "payment-failed local subscription has unexpected Stripe status; skipping downgrade",
          {
            orgId: candidate.orgId,
            subscriptionId: stripeCandidate.stripeSubscriptionId,
            status: subscription.status,
          },
        );
        return [];
      }

      await set(
        refreshRecoveredBillingCandidate$,
        stripeCandidate,
        subscription,
        syncedFields,
        signal,
      );
      return [];
    }

    if (!stripePeriodEnd) {
      L.warn(
        "payment-failed subscription missing paid-through in Stripe; downgrading",
        {
          orgId: candidate.orgId,
          subscriptionId: stripeCandidate.stripeSubscriptionId,
          status: subscription.status,
        },
      );
    } else if (stripePeriodEnd > staleBefore) {
      await set(
        refreshPaymentFailedPaidThroughCandidate$,
        stripeCandidate,
        subscription,
        syncedFields,
        signal,
      );
      return [];
    }

    return await set(
      downgradePaymentFailedBillingCandidate$,
      stripeCandidate,
      subscription,
      syncedFields,
      signal,
    );
  },
);

/** Own each expiration before the legacy plan projection runs. */
const expireAtomGrantCandidates$ = command(
  async (
    { set },
    args: {
      readonly candidates: readonly AtomGrantCandidate[];
      readonly at: Date;
    },
    signal: AbortSignal,
  ) => {
    const ready: AtomGrantCandidate[] = [];
    for (const candidate of args.candidates) {
      const { orgId } = candidate;
      const result = await settle(
        set(expireOrgCreditsAt$, { orgId, at: args.at }, signal),
        signal,
      );
      signal.throwIfAborted();
      if (!result.ok) {
        L.warn("Atom grant candidate expiration failed", {
          orgId,
          error: result.error,
        });
        continue;
      }
      ready.push(candidate);
    }
    return ready;
  },
);

const reconcileAtomGrantCandidate$ = command(
  async function reconcileAtomGrantCandidate(
    { set },
    context: ReconcileBillingContext,
    candidate: AtomGrantCandidate,
    signal: AbortSignal,
  ): Promise<string[]> {
    const { now } = context;
    const db = set(writeDb$);
    const changed = db.$with("reconciled_expired_atom_organization").as(
      db
        .update(orgMetadata)
        .set({
          tier: CANCELED_SUBSCRIPTION_TARGET_TIER,
          subscriptionStatus: "expired",
          cancelAtPeriodEnd: false,
          currentPeriodEnd: null,
          pendingSubscriptionScheduleId: null,
          pendingSubscriptionTargetTier: null,
          pendingSubscriptionChangeAt: null,
          updatedAt: now,
        })
        .where(
          and(
            eq(orgMetadata.orgId, candidate.orgId),
            inArray(orgMetadata.tier, PAID_TIERS),
            isNull(orgMetadata.stripeSubscriptionId),
            inArray(orgMetadata.subscriptionStatus, [
              ...INVOICE_GRANT_STATUSES,
            ]),
            isNotNull(orgMetadata.currentPeriodEnd),
            lte(orgMetadata.currentPeriodEnd, now),
          ),
        )
        .returning({ orgId: orgMetadata.orgId }),
    );
    // Only the actual expired organization can publish free capabilities.
    const projected = canceledPlanSnapshotProjectionCte(
      db,
      "reconciled_expired_atom_plan",
      db.select({ orgId: changed.orgId }).from(changed).getSQL(),
      {
        orgId: candidate.orgId,
        tier: CANCELED_SUBSCRIPTION_TARGET_TIER,
        source: "stripe_invoice_grant",
      },
    );
    const rows = await db.with(changed, projected).select().from(changed);
    signal.throwIfAborted();
    return rows.map((row) => {
      return row.orgId;
    });
  },
);

const reconcileConcurrencyCandidate$ = command(
  async function reconcileConcurrencyCandidate(
    { set },
    context: ReconcileBillingContext,
    candidate: ConcurrencyCandidate,
    signal: AbortSignal,
  ): Promise<string[]> {
    const { stripe, now, staleBefore } = context;
    const db = set(writeDb$);
    const subscription = await stripe.subscriptions.retrieve(
      candidate.stripeSubscriptionId,
    );
    signal.throwIfAborted();

    // This candidate is already bound to a genuine live concurrency component.
    const item = findConcurrencySubscriptionItem(subscription.items.data);
    const periodEnd = concurrencySubscriptionPeriodEnd(subscription.items.data);
    const slots = concurrencySubscriptionSlots(subscription.items.data);
    const isPaymentFailed = subscriptionIsPaymentFailed(subscription);
    const syncedFields = {
      subscriptionStatus: subscription.status,
      cancelAtPeriodEnd:
        (subscription.cancel_at_period_end &&
          knownBillingPlanPriceItem(subscription.items.data) === undefined) ||
        (candidate.cancelAtPeriodEnd &&
          subscription.schedule !== null &&
          subscription.schedule !== undefined),
      updatedAt: concurrencySubscriptionUpdatedAt(now),
      ...(periodEnd ? { currentPeriodEnd: periodEnd } : {}),
      ...(item ? { stripePriceId: item.price.id } : {}),
      ...(slots ? { slots } : {}),
    };
    const currentCandidate = concurrencySubscriptionRowVersionWhere(candidate);
    const updateCandidate = async (
      fields: PgUpdateSetSource<typeof orgConcurrencySubscriptions>,
    ) => {
      const rows = await db
        .update(orgConcurrencySubscriptions)
        .set(fields)
        .where(currentCandidate)
        .returning({
          subscriptionId: orgConcurrencySubscriptions.stripeSubscriptionId,
        });
      signal.throwIfAborted();
      return rows.map((row) => {
        return row.subscriptionId;
      });
    };

    if (subscription.status === "canceled") {
      return await updateCandidate({
        subscriptionStatus: "canceled",
        cancelAtPeriodEnd: false,
        currentPeriodEnd: now,
        updatedAt: concurrencySubscriptionUpdatedAt(now),
      });
    }

    if (!isPaymentFailed) {
      if (!item) {
        L.warn(
          "payment-failed concurrency subscription has unexpected Stripe price; skipping",
          {
            orgId: candidate.orgId,
            subscriptionId: candidate.stripeSubscriptionId,
            status: subscription.status,
          },
        );
        return [];
      }

      await updateCandidate(syncedFields);
      signal.throwIfAborted();
      return [];
    }

    if (!periodEnd) {
      L.warn(
        "payment-failed concurrency subscription missing paid-through in Stripe; expiring",
        {
          orgId: candidate.orgId,
          subscriptionId: candidate.stripeSubscriptionId,
          status: subscription.status,
        },
      );
    } else if (periodEnd > staleBefore) {
      await updateCandidate(syncedFields);
      signal.throwIfAborted();
      return [];
    }

    return await updateCandidate({
      ...syncedFields,
      subscriptionStatus: subscription.status,
    });
  },
);

function reconcileCandidateReadPlans(now: Date, staleBefore: Date) {
  return {
    billing: {
      columns: {
        orgId: orgMetadata.orgId,
        stripeSubscriptionId: orgMetadata.stripeSubscriptionId,
      },
      condition: and(
        inArray(orgMetadata.tier, PAID_TIERS),
        isNotNull(orgMetadata.stripeSubscriptionId),
        inArray(orgMetadata.subscriptionStatus, [
          ...PAYMENT_FAILED_SUBSCRIPTION_STATUSES,
        ]),
        or(
          isNull(orgMetadata.currentPeriodEnd),
          lte(orgMetadata.currentPeriodEnd, staleBefore),
        ),
      ),
    },
    atomGrant: {
      columns: {
        orgId: orgMetadata.orgId,
      },
      condition: and(
        inArray(orgMetadata.tier, PAID_TIERS),
        isNull(orgMetadata.stripeSubscriptionId),
        inArray(orgMetadata.subscriptionStatus, [...INVOICE_GRANT_STATUSES]),
        isNotNull(orgMetadata.currentPeriodEnd),
        lte(orgMetadata.currentPeriodEnd, now),
      ),
    },
    concurrency: {
      columns: {
        orgId: orgConcurrencySubscriptions.orgId,
        stripeSubscriptionId: orgConcurrencySubscriptions.stripeSubscriptionId,
        cancelAtPeriodEnd: orgConcurrencySubscriptions.cancelAtPeriodEnd,
        rowVersion: sql`${orgConcurrencySubscriptions}.xmin::text`.mapWith(
          pgTextDecoder,
        ),
        updatedAtText:
          sql`${orgConcurrencySubscriptions.updatedAt}::text`.mapWith(
            pgTextDecoder,
          ),
      },
      condition: and(
        or(
          and(
            inArray(orgConcurrencySubscriptions.subscriptionStatus, [
              ...CONCURRENCY_SUBSCRIPTION_PAYMENT_FAILED_STATUSES,
            ]),
            or(
              isNull(orgConcurrencySubscriptions.currentPeriodEnd),
              lte(orgConcurrencySubscriptions.currentPeriodEnd, staleBefore),
            ),
          ),
          and(
            inArray(orgConcurrencySubscriptions.subscriptionStatus, [
              "active",
              "trialing",
              ...CONCURRENCY_SUBSCRIPTION_PAYMENT_FAILED_STATUSES,
            ]),
            // Provider observations can arrive out of order during overlap
            // with old webhook writers. Repair each live identity daily;
            // this never creates an invoice, payment or credit grant.
            sql`(hashtext(${orgConcurrencySubscriptions.stripeSubscriptionId}) & 2147483647) % 24 = ${now.getUTCHours()}`,
          ),
        ),
      ),
    },
  };
}

const reconcileCandidateRows$ = command(async function reconcileCandidateRows(
  { set },
  context: ReconcileBillingContext,
  rows: ReconcileCandidateRows,
  signal: AbortSignal,
): Promise<ReconciledCandidateRows> {
  const downgradedOrgIds: string[] = [];
  const expiredConcurrencyIds: string[] = [];

  for (const candidate of rows.candidates) {
    const result = await settle(
      set(reconcileBillingCandidate$, context, candidate, signal),
      signal,
    );
    if (!result.ok) {
      L.warn("billing plan candidate reconciliation failed", {
        orgId: candidate.orgId,
        subscriptionId: candidate.stripeSubscriptionId,
        error: result.error,
      });
      continue;
    }
    downgradedOrgIds.push(...result.value);
  }
  for (const candidate of rows.atomGrantCandidates) {
    const result = await settle(
      set(reconcileAtomGrantCandidate$, context, candidate, signal),
      signal,
    );
    if (!result.ok) {
      L.warn("Atom grant candidate reconciliation failed", {
        orgId: candidate.orgId,
        error: result.error,
      });
      continue;
    }
    downgradedOrgIds.push(...result.value);
  }
  for (const candidate of rows.concurrencyCandidates) {
    const result = await settle(
      set(reconcileConcurrencyCandidate$, context, candidate, signal),
      signal,
    );
    if (!result.ok) {
      L.warn("concurrency candidate reconciliation failed", {
        orgId: candidate.orgId,
        subscriptionId: candidate.stripeSubscriptionId,
        error: result.error,
      });
      continue;
    }
    expiredConcurrencyIds.push(...result.value);
  }
  return { downgradedOrgIds, expiredConcurrencyIds };
});

/**
 * Invitation recovery first commits accepted local allocations; the daily
 * configuration sweep then converges Stripe from those records by identity.
 */
const reconcileUsagePackInvitationsAndConfiguration$ = command(
  async ({ set }, signal: AbortSignal): Promise<number> => {
    const invitations = await set(
      reconcileUsagePackInvitationPurchases$,
      signal,
    );
    signal.throwIfAborted();
    const configuration = await settle(
      set(syncUsagePackSubscriptionConfigurations$, signal),
      signal,
    );
    if (!configuration.ok) {
      L.warn("usage pack Stripe configuration sweep failed", {
        error: configuration.error,
      });
    } else if (
      configuration.value.updated > 0 ||
      configuration.value.failed > 0
    ) {
      L.warn("usage pack Stripe configuration reconciled", configuration.value);
    }
    return invitations;
  },
);

export const reconcileBillingEntitlements$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<{ readonly downgraded: number }> => {
    const db = set(writeDb$);
    const stripe = getStripeClient();
    const now = nowDate();
    const staleBefore = new Date(
      now.getTime() - PAYMENT_FAILURE_DOWNGRADE_GRACE_MS,
    );

    const checkoutReplay = await settle(
      set(reconcileUndeliveredStripePaidCheckoutSessions$, signal),
      signal,
    );
    if (!checkoutReplay.ok) {
      L.warn("undelivered Stripe paid Checkout sweep failed", {
        error: checkoutReplay.error,
      });
    }
    signal.throwIfAborted();
    const replay = await settle(
      set(reconcileUndeliveredStripePaidInvoices$, signal),
      signal,
    );
    if (!replay.ok) {
      L.warn("undelivered Stripe paid invoice sweep failed", {
        error: replay.error,
      });
    }
    signal.throwIfAborted();

    const usagePackMigrationReconciliation = await set(
      reconcileUsagePackSubscriptionMigrations$,
      signal,
    );
    signal.throwIfAborted();
    const emptyCancellations = await set(
      reconcileUsagePackSubscriptions$,
      signal,
    );
    signal.throwIfAborted();
    for (const cancellation of emptyCancellations) {
      const canceled = await settle(
        set(cancelEmptyUsagePackSubscription$, cancellation, signal),
        signal,
      );
      signal.throwIfAborted();
      if (!canceled.ok) {
        L.error("empty usage pack cancellation reconciliation failed", {
          usagePackSubscriptionId: cancellation.usagePackSubscriptionId,
          error: canceled.error,
        });
      }
    }
    await set(reconcileUsagePackCreditRefunds$, signal);
    signal.throwIfAborted();

    const invitationPurchasesReconciled = await set(
      reconcileUsagePackInvitationsAndConfiguration$,
      signal,
    );
    const stripeDowngradedOrgIds = await set(
      reconcileStripeSubscriptionSnapshots$,
      signal,
    );
    signal.throwIfAborted();

    const candidateRows = await (async (): Promise<ReconcileCandidateRows> => {
      const plans = reconcileCandidateReadPlans(now, staleBefore);
      const [candidates, atomGrantCandidates, concurrencyCandidates] =
        await Promise.all([
          db
            .select(plans.billing.columns)
            .from(orgMetadata)
            .where(plans.billing.condition),
          db
            .select(plans.atomGrant.columns)
            .from(orgMetadata)
            .where(plans.atomGrant.condition),
          db
            .select(plans.concurrency.columns)
            .from(orgConcurrencySubscriptions)
            .where(plans.concurrency.condition),
        ]);
      return { candidates, atomGrantCandidates, concurrencyCandidates };
    })();
    signal.throwIfAborted();

    const atomGrantCandidates = await set(
      expireAtomGrantCandidates$,
      { candidates: candidateRows.atomGrantCandidates, at: now },
      signal,
    );
    const reconciledCandidates = await set(
      reconcileCandidateRows$,
      { stripe, now, staleBefore },
      { ...candidateRows, atomGrantCandidates },
      signal,
    );
    const downgradedOrgIds = [
      ...stripeDowngradedOrgIds,
      ...reconciledCandidates.downgradedOrgIds,
    ];
    const { expiredConcurrencyIds } = reconciledCandidates;

    for (const orgId of new Set(downgradedOrgIds)) {
      await set(
        disableIneligibleWorkflowWebhookAutomationsForOrg$,
        { orgId },
        signal,
      );
      signal.throwIfAborted();
    }

    if (expiredConcurrencyIds.length > 0) {
      L.warn("stale payment-failed concurrency subscriptions expired", {
        count: expiredConcurrencyIds.length,
        subscriptionIds: expiredConcurrencyIds.slice(0, 10),
      });
    }
    logUsagePackMigrationReconciliation(usagePackMigrationReconciliation);
    if (invitationPurchasesReconciled > 0) {
      L.warn("usage pack invitation purchases reconciled", {
        count: invitationPurchasesReconciled,
      });
    }
    return { downgraded: downgradedOrgIds.length };
  },
);
