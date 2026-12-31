import { stripAttributionMetadata } from "../../lib/attribution-metadata";
import {
  orgTierSchema,
  type OrgTier,
} from "@okouai/api-contracts/contracts/orgs";
import type { OrgPlanEntitlementSourceMetadata } from "@okouai/db/jsonb-contracts/org-plan-entitlement";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { sql, type SQL } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { planLimits } from "./org-plan-entitlement-tier-values";

export interface UpsertOrgPlanEntitlementArgs {
  readonly orgId: string;
  readonly tier: OrgTier;
  readonly source:
    | "stripe_subscription"
    | "stripe_atom_grant"
    | "stripe_invoice_grant"
    | "org_metadata_bootstrap"
    | "org_metadata_migration";
  readonly status?: string;
  readonly stripeSubscriptionId?: string | null;
  readonly stripePriceId?: string | null;
  readonly currentPeriodStart?: Date | null;
  readonly currentPeriodEnd?: Date | null;
  readonly cancelAt?: Date | null;
  readonly expiresAt?: Date | null;
  readonly showUsagePack?: boolean;
  readonly cn2RelayAllowed?: boolean;
  readonly sourceMetadata?: OrgPlanEntitlementSourceMetadata;
}

export function parseCn2RelayAllowedMetadata(
  metadata: Readonly<Record<string, string | undefined>> | null | undefined,
): boolean {
  return metadata?.cn2RelayAllowed === "true";
}

// Invoice and usage-pack projections retain only the subscription metadata
// needed to resolve relays. A renewal without the key clears the old grant.
export function subscriptionRelayMetadata(
  metadata: Readonly<Record<string, string | undefined>> | null | undefined,
): OrgPlanEntitlementSourceMetadata {
  const relayScopes = metadata?.relayScopes;
  return relayScopes === undefined ? {} : { relayScopes };
}

interface ResolvedStripeSubscriptionSnapshot {
  readonly stripeSubscriptionId: string | null;
  readonly sourceMetadata: OrgPlanEntitlementSourceMetadata;
}

export function resolveStripeSubscriptionSnapshot(
  args: Pick<
    UpsertOrgPlanEntitlementArgs,
    "orgId" | "stripeSubscriptionId" | "sourceMetadata"
  >,
): ResolvedStripeSubscriptionSnapshot {
  const sourceMetadata = stripAttributionMetadata(args.sourceMetadata ?? {});
  return {
    stripeSubscriptionId: args.stripeSubscriptionId ?? null,
    sourceMetadata,
  };
}

// Only outgoing API versions read this column. They expand it with
// generate_series during registration, so preserve their bounded values
// until they drain. Current registration never consults this projection.
const legacyComputerSlots: Readonly<Record<OrgTier, number>> = {
  "limited-free-1": 1,
  pro: 5,
  team: 100,
};

export function orgPlanEntitlementValues(
  args: UpsertOrgPlanEntitlementArgs,
  stripeSubscriptionSnapshot: ResolvedStripeSubscriptionSnapshot,
  at?: Date,
) {
  const limits = planLimits(args.tier, args.stripePriceId);
  const updatedAt = at ?? nowDate();
  const showUsagePack =
    (args.tier === "pro" || args.tier === "team") &&
    args.showUsagePack === true;
  return {
    orgId: args.orgId,
    planKey: args.tier,
    planRank: limits.planRank,
    computerLimit: legacyComputerSlots[args.tier],
    reverificationAllowed: limits.reverificationAllowed,
    computerAccessLimitAllowed: limits.computerAccessLimitAllowed,
    cn2RelayAllowed: args.cn2RelayAllowed === true,
    source: args.source,
    status: args.status ?? "active",
    baseConcurrencyLimit: limits.baseConcurrencyLimit,
    canBuyConcurrency: limits.canBuyConcurrency,
    canBuyCredits: limits.canBuyCredits,
    showUsagePack,
    autoRechargeAllowed: limits.autoRechargeAllowed,
    restrictedBuiltInModels: limits.restrictedBuiltInModels,
    workflowWebhookTriggerAllowed: limits.workflowWebhookAutomationAllowed,
    audioLifetimeLimit: limits.audioLifetimeLimit,
    audioDailyRateLimit: limits.audioDailyRateLimit,
    audioDailyDurationSeconds: limits.audioDailyDurationSeconds,
    stripeSubscriptionId: stripeSubscriptionSnapshot.stripeSubscriptionId,
    stripePriceId: args.stripePriceId ?? null,
    currentPeriodStart: args.currentPeriodStart ?? null,
    currentPeriodEnd: args.currentPeriodEnd ?? null,
    cancelAt: args.cancelAt ?? null,
    expiresAt: args.expiresAt ?? null,
    sourceMetadata: stripeSubscriptionSnapshot.sourceMetadata,
    updatedAt,
  };
}

export type PlanEntitlementProjection = Omit<
  ReturnType<typeof orgPlanEntitlementValues>,
  "orgId"
>;

export function orgPlanEntitlementUpdateValues(
  values: PlanEntitlementProjection,
) {
  return {
    ...values,
    stripeProductId: null,
    metadataHash: null,
  };
}

export function usagePackSubscriptionEntitlementValues(args: {
  readonly orgId: string;
  readonly tier: OrgTier;
  readonly planPriceId: string;
  readonly periodStart: Date | null;
  readonly periodEnd: Date | null;
  readonly subscription: {
    readonly id: string;
    readonly status: string;
    readonly cancel_at?: number | null;
    readonly cancel_at_period_end?: boolean | null;
    readonly metadata?: Readonly<Record<string, string | undefined>> | null;
  };
  readonly subscriptionOwner: string | undefined;
}) {
  const duplicateOwner =
    args.subscriptionOwner !== undefined &&
    args.subscriptionOwner !== args.orgId;
  const cancelAt =
    typeof args.subscription.cancel_at === "number" &&
    Number.isSafeInteger(args.subscription.cancel_at) &&
    args.subscription.cancel_at > 0
      ? new Date(args.subscription.cancel_at * 1000)
      : args.subscription.cancel_at_period_end
        ? args.periodEnd
        : null;
  return {
    ...orgPlanEntitlementValues(
      {
        orgId: args.orgId,
        tier: args.tier,
        source: "stripe_subscription",
        status: args.subscription.status,
        stripeSubscriptionId: args.subscription.id,
        stripePriceId: args.planPriceId,
        currentPeriodStart: args.periodStart,
        currentPeriodEnd: args.periodEnd,
        cancelAt,
        expiresAt: cancelAt,
        showUsagePack: true,
        cn2RelayAllowed: parseCn2RelayAllowedMetadata(
          args.subscription.metadata,
        ),
      },
      {
        stripeSubscriptionId: duplicateOwner ? null : args.subscription.id,
        sourceMetadata: duplicateOwner
          ? {
              stripeSubscriptionSnapshotSkipped:
                "duplicate_stripe_subscription_id",
            }
          : subscriptionRelayMetadata(args.subscription.metadata),
      },
    ),
    stripeProductId: null,
    metadataHash: null,
  };
}

const DEFAULT_ENTITLEMENT_VALUE_COLUMNS = sql`
  plan_key, plan_rank, source, status, base_concurrency_limit,
  can_buy_concurrency, can_buy_credits, show_usage_pack, auto_recharge_allowed,
  restricted_built_in_models, workflow_webhook_trigger_allowed, computer_limit, reverification_allowed,
  computer_access_limit_allowed, cn2_relay_allowed,
  audio_lifetime_limit, audio_daily_rate_limit, audio_daily_duration_seconds,
  stripe_subscription_id, stripe_price_id, current_period_start,
  current_period_end, cancel_at, expires_at, source_metadata, updated_at
`;

function defaultOrgPlanEntitlementValueRows(orgId: string): SQL[] {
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
      ${values.computerLimit}::integer, ${values.reverificationAllowed}::boolean,
      ${values.computerAccessLimitAllowed}::boolean,
      ${values.cn2RelayAllowed}::boolean,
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

/**
 * Insert the default entitlement matching a parent metadata CTE's actual tier
 * without touching any existing entitlement row.
 */
export function defaultOrgPlanEntitlementInsertSql(args: {
  readonly orgId: string;
  readonly metadataFrom: SQL;
  readonly metadataOrgId: SQL;
  readonly metadataTier: SQL;
}): SQL {
  const entitlementRows = defaultOrgPlanEntitlementValueRows(args.orgId);
  return sql`INSERT INTO ${orgPlanEntitlements} (
    org_id, ${DEFAULT_ENTITLEMENT_VALUE_COLUMNS}
  ) SELECT ${args.metadataOrgId}, entitlement_values.* FROM ${args.metadataFrom}
    JOIN (VALUES ${sql.join(entitlementRows, sql`, `)}) AS entitlement_values (
      ${DEFAULT_ENTITLEMENT_VALUE_COLUMNS}
    ) ON ${args.metadataTier} = entitlement_values.plan_key
  ON CONFLICT (org_id) DO NOTHING`;
}

/**
 * Execute an org_metadata bootstrap CTE together with its default
 * org_plan_entitlements initialization in one atomic statement.
 */
export function bootstrapOrgMetadataWithDefaultEntitlementSql(args: {
  readonly orgId: string;
  readonly metadata: SQL;
  readonly selectSql?: SQL;
}): SQL {
  const insertEntitlement = defaultOrgPlanEntitlementInsertSql({
    orgId: args.orgId,
    metadataFrom: sql`metadata`,
    metadataOrgId: sql`metadata.org_id`,
    metadataTier: sql`metadata.tier`,
  });
  return args.selectSql
    ? sql`WITH metadata AS (${args.metadata}), default_entitlement AS (${insertEntitlement}) ${args.selectSql}`
    : sql`WITH metadata AS (${args.metadata}) ${insertEntitlement}`;
}
