import type { OrgTier } from "@okouai/api-contracts/contracts/orgs";

import { env } from "../../lib/env";

interface OrgTierLimits {
  readonly computerLimit: number;
  readonly computerUpgradeTier: "pro" | "team" | null;
  readonly reverificationAllowed: boolean;
  readonly computerAccessLimitAllowed: boolean;
  readonly planRank: number;
  readonly hostedSiteCustomDomainsAllowed: boolean;
  readonly baseConcurrencyLimit: number;
  readonly canBuyConcurrency: boolean;
  readonly canBuyCredits: boolean;
  readonly autoRechargeAllowed: boolean;
  readonly restrictedBuiltInModels: boolean;
  readonly workflowWebhookAutomationAllowed: boolean;
  readonly audioLifetimeLimit: number | null;
  readonly audioDailyRateLimit: number;
  readonly audioDailyDurationSeconds: number;
}

/**
 * Tier values captured into org_plan_entitlements during billing writes.
 */
export const ORG_PLAN_ENTITLEMENT_TIER_VALUES: Readonly<
  Record<OrgTier, OrgTierLimits>
> = {
  "limited-free-1": {
    planRank: 0,
    computerLimit: 1,
    computerUpgradeTier: "pro",
    reverificationAllowed: false,
    computerAccessLimitAllowed: false,
    hostedSiteCustomDomainsAllowed: false,
    baseConcurrencyLimit: 2,
    canBuyConcurrency: false,
    canBuyCredits: true,
    autoRechargeAllowed: false,
    restrictedBuiltInModels: true,
    workflowWebhookAutomationAllowed: false,
    audioLifetimeLimit: 10,
    audioDailyRateLimit: 40,
    audioDailyDurationSeconds: 10 * 60,
  },
  pro: {
    planRank: 1,
    computerLimit: 5,
    computerUpgradeTier: "team",
    reverificationAllowed: false,
    computerAccessLimitAllowed: false,
    hostedSiteCustomDomainsAllowed: true,
    baseConcurrencyLimit: 3,
    canBuyConcurrency: false,
    canBuyCredits: true,
    autoRechargeAllowed: true,
    restrictedBuiltInModels: false,
    workflowWebhookAutomationAllowed: false,
    audioLifetimeLimit: null,
    audioDailyRateLimit: 300,
    audioDailyDurationSeconds: 200 * 60,
  },
  team: {
    planRank: 2,
    computerLimit: 100,
    computerUpgradeTier: null,
    reverificationAllowed: true,
    computerAccessLimitAllowed: true,
    hostedSiteCustomDomainsAllowed: true,
    baseConcurrencyLimit: 10,
    canBuyConcurrency: true,
    canBuyCredits: true,
    autoRechargeAllowed: true,
    restrictedBuiltInModels: false,
    workflowWebhookAutomationAllowed: true,
    audioLifetimeLimit: null,
    audioDailyRateLimit: 500,
    audioDailyDurationSeconds: 500 * 60,
  },
};

// Keep version membership independent of checkout order so retiring a Price
// from sale never changes the entitlement on renewal.
export function isProV2Price(priceId: string): boolean {
  return env("OKOU_PRICE_USAGE_PACK_PLAN_PRO_V2")?.includes(priceId) ?? false;
}

export function planLimits(
  tier: OrgTier,
  priceId?: string | null,
): OrgTierLimits {
  const defaults = ORG_PLAN_ENTITLEMENT_TIER_VALUES[tier];
  if (tier === "pro" && priceId && isProV2Price(priceId)) {
    return { ...defaults, baseConcurrencyLimit: 2 };
  }
  return defaults;
}
