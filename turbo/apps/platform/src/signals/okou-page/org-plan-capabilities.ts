import type { BillingStatusResponse } from "@okouai/api-contracts/contracts/billing";
import { computed } from "ccstate";

import { billingStatusAsync$ } from "./billing.ts";

export interface OrgPlanCapabilities {
  readonly status: "active" | "suspended";
  readonly canBuyConcurrency: boolean;
  readonly canBuyCredits: boolean;
  readonly canEarnInviteBonus: boolean;
  readonly showUsagePack: boolean;
  readonly autoRechargeAllowed: boolean;
  readonly restrictedBuiltInModels: boolean;
  readonly workflowWebhookAutomationAllowed: boolean;
}

export function orgPlanCapabilitiesFromBilling(
  billing: BillingStatusResponse,
): OrgPlanCapabilities {
  return {
    canBuyConcurrency: billing.canBuyConcurrency,
    canBuyCredits: billing.canBuyCredits,
    canEarnInviteBonus: billing.tier !== "limited-free-1",
    showUsagePack: billing.showUsagePack,
    status: billing.status,
    autoRechargeAllowed: billing.autoRechargeAllowed,
    restrictedBuiltInModels: billing.restrictedBuiltInModels,
    workflowWebhookAutomationAllowed: billing.workflowWebhookAutomationAllowed,
  };
}

export const orgPlanCapabilities$ = computed(async (get) => {
  return orgPlanCapabilitiesFromBilling(await get(billingStatusAsync$));
});
