import type { BillingStatusResponse } from "@okouai/api-contracts/contracts/billing";

export function currentPlanCanBuyCredits(
  billing: BillingStatusResponse,
): boolean {
  return billing.canBuyCredits === true;
}
