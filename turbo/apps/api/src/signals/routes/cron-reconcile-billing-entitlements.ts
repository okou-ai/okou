import { cronReconcileBillingEntitlementsContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { reconcileOrgMemberLimits$ } from "../services/org-member-limit.service";
import { reconcileBillingEntitlements$ } from "../services/cron-billing-entitlements.service";
import { cronSuccessRoute } from "./cron-auth";

const reconcileBillingEntitlementsRoute$ = cronSuccessRoute(
  command(async ({ set }, signal: AbortSignal) => {
    const result = await set(reconcileBillingEntitlements$, signal);
    signal.throwIfAborted();
    await set(reconcileOrgMemberLimits$, signal);
    return result;
  }),
);

export const cronReconcileBillingEntitlementsRoutes: readonly RouteEntry[] = [
  {
    route: cronReconcileBillingEntitlementsContract.reconcile,
    handler: reconcileBillingEntitlementsRoute$,
  },
];
