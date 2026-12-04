import type { OrgTier } from "@okouai/api-contracts/contracts/orgs";

interface OrgTierLimits {
  readonly planRank: number;
  readonly hostedSiteCustomDomainsAllowed: boolean;
  readonly baseConcurrencyLimit: number;
  readonly canBuyConcurrency: boolean;
  readonly canBuyCredits: boolean;
  readonly autoRechargeAllowed: boolean;
  readonly restrictedBuiltInModels: boolean;
  readonly workflowWebhookAutomationAllowed: boolean;
  /** Send attempts per inviter, shared across free workspaces. */
  readonly memberInvitationLifetimeLimit: number | null;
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
    hostedSiteCustomDomainsAllowed: false,
    baseConcurrencyLimit: 2,
    canBuyConcurrency: false,
    canBuyCredits: true,
    autoRechargeAllowed: false,
    restrictedBuiltInModels: true,
    workflowWebhookAutomationAllowed: false,
    memberInvitationLifetimeLimit: 3,
    audioLifetimeLimit: 10,
    audioDailyRateLimit: 40,
    audioDailyDurationSeconds: 10 * 60,
  },
  pro: {
    planRank: 1,
    hostedSiteCustomDomainsAllowed: true,
    baseConcurrencyLimit: 3,
    canBuyConcurrency: false,
    canBuyCredits: true,
    autoRechargeAllowed: true,
    restrictedBuiltInModels: false,
    workflowWebhookAutomationAllowed: false,
    memberInvitationLifetimeLimit: null,
    audioLifetimeLimit: null,
    audioDailyRateLimit: 300,
    audioDailyDurationSeconds: 200 * 60,
  },
  team: {
    planRank: 2,
    hostedSiteCustomDomainsAllowed: true,
    baseConcurrencyLimit: 10,
    canBuyConcurrency: true,
    canBuyCredits: true,
    autoRechargeAllowed: true,
    restrictedBuiltInModels: false,
    workflowWebhookAutomationAllowed: true,
    memberInvitationLifetimeLimit: null,
    audioLifetimeLimit: null,
    audioDailyRateLimit: 500,
    audioDailyDurationSeconds: 500 * 60,
  },
};
