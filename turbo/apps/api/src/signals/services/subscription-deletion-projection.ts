import type { OrgPlanEntitlementSourceMetadata } from "@okouai/db/jsonb-contracts/org-plan-entitlement";
import type { SQL } from "drizzle-orm";
import {
  orgPlanEntitlementUpdateValues,
  orgPlanEntitlementValues,
  type PlanEntitlementProjection,
} from "./org-plan-entitlements.service";
import { planEntitlementProjectionInsertSql } from "./subscription-plan-projection";

/** Pure canceled capability values; organization identity comes only from SQL RETURNING. */
export function canceledPlanEntitlementProjection(
  sourceMetadata: OrgPlanEntitlementSourceMetadata,
  at: Date,
): PlanEntitlementProjection {
  const { orgId: _, ...projection } = orgPlanEntitlementValues(
    { orgId: "", tier: "limited-free-1", source: "stripe_subscription" },
    { stripeSubscriptionId: null, sourceMetadata },
    at,
  );
  return projection;
}

export const canceledPlanEntitlementConflictValues =
  orgPlanEntitlementUpdateValues;

/** Pure SQL only. parentOrgIds must be the SELECT of this command's actual parent RETURNING. */
export function canceledPlanEntitlementInsertSql(
  parentOrgIds: SQL,
  values: PlanEntitlementProjection,
): SQL {
  return planEntitlementProjectionInsertSql(parentOrgIds, values, {
    rowAlias: "canceled_plan_rows",
  });
}
