import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { and, eq, exists, ne, sql, type SQL } from "drizzle-orm";
import { PgDialect, QueryBuilder } from "drizzle-orm/pg-core";
import {
  orgPlanEntitlementUpdateValues,
  orgPlanEntitlementValues,
  type PlanEntitlementProjection,
} from "./org-plan-entitlements.service";

type StripePlanEntitlementProjection = ReturnType<
  typeof orgPlanEntitlementValues
>;

/** Preserve the existing duplicate-owner decision within the publication snapshot. */
function stripeSubscriptionSnapshotSql(
  values: StripePlanEntitlementProjection,
) {
  const query = new QueryBuilder();
  const duplicateOwner = values.stripeSubscriptionId
    ? exists(
        query
          .select({ orgId: orgPlanEntitlements.orgId })
          .from(orgPlanEntitlements)
          .where(
            and(
              eq(
                orgPlanEntitlements.stripeSubscriptionId,
                values.stripeSubscriptionId,
              ),
              ne(orgPlanEntitlements.orgId, values.orgId),
            ),
          ),
      )
    : sql`false`;
  const duplicateMetadata = {
    ...values.sourceMetadata,
    stripeSubscriptionSnapshotSkipped: "duplicate_stripe_subscription_id",
  };
  return {
    stripeSubscriptionId: sql`CASE WHEN ${duplicateOwner} THEN NULL
      ELSE ${sql.param(values.stripeSubscriptionId, orgPlanEntitlements.stripeSubscriptionId)} END`,
    sourceMetadata: sql`CASE WHEN ${duplicateOwner}
      THEN ${sql.param(duplicateMetadata, orgPlanEntitlements.sourceMetadata)}::jsonb
      ELSE ${sql.param(values.sourceMetadata, orgPlanEntitlements.sourceMetadata)}::jsonb END`,
  };
}

interface PlanEntitlementInsertOptions {
  readonly rowAlias: "canceled_plan_rows" | "updated_plan_rows";
  readonly showUsagePack?: SQL;
  readonly stripeSubscriptionId?: SQL;
  readonly sourceMetadata?: SQL;
  readonly updateFromExcluded?: boolean;
}

const PROJECTION_INSERT_KEYS = [
  "planKey",
  "planRank",
  "source",
  "status",
  "baseConcurrencyLimit",
  "canBuyConcurrency",
  "canBuyCredits",
  "showUsagePack",
  "autoRechargeAllowed",
  "restrictedBuiltInModels",
  "workflowWebhookTriggerAllowed",
  "computerLimit",
  "reverificationAllowed",
  "computerAccessLimitAllowed",
  "cn2RelayAllowed",
  "audioLifetimeLimit",
  "audioDailyRateLimit",
  "audioDailyDurationSeconds",
  "stripeSubscriptionId",
  "stripePriceId",
  "currentPeriodStart",
  "currentPeriodEnd",
  "cancelAt",
  "expiresAt",
  "sourceMetadata",
  "updatedAt",
] as const;

function planEntitlementUpdateSet(
  values: PlanEntitlementProjection,
  updateFromExcluded: boolean,
): SQL {
  const reset = orgPlanEntitlementUpdateValues(values);
  const keys = Object.keys(reset) as (keyof typeof reset)[];
  const setRecord: Record<string, SQL> = {};
  for (const key of keys) {
    const column = orgPlanEntitlements[key];
    setRecord[key] =
      updateFromExcluded &&
      (key === "showUsagePack" ||
        key === "stripeSubscriptionId" ||
        key === "sourceMetadata")
        ? sql`excluded.${sql.identifier(column.name)}`
        : sql`${sql.param(reset[key], column)}`;
  }
  return new PgDialect().buildUpdateSet(orgPlanEntitlements, setRecord);
}

export function planEntitlementProjectionInsertSql(
  parentOrgIds: SQL,
  values: PlanEntitlementProjection,
  options: PlanEntitlementInsertOptions,
): SQL {
  const updateSet = planEntitlementUpdateSet(
    values,
    options.updateFromExcluded === true,
  );
  const rowRef =
    options.rowAlias === "canceled_plan_rows"
      ? sql`canceled_plan_rows`
      : sql`updated_plan_rows`;
  const overrides: Partial<
    Record<(typeof PROJECTION_INSERT_KEYS)[number], SQL | undefined>
  > = {
    showUsagePack: options.showUsagePack,
    stripeSubscriptionId: options.stripeSubscriptionId,
    sourceMetadata: options.sourceMetadata,
  };
  const columnNames = [
    sql.identifier(orgPlanEntitlements.orgId.name),
    ...PROJECTION_INSERT_KEYS.map((key) => {
      return sql.identifier(orgPlanEntitlements[key].name);
    }),
  ];
  const selectValues = [
    sql`${rowRef}.org_id`,
    ...PROJECTION_INSERT_KEYS.map((key) => {
      return overrides[key] ?? sql.param(values[key], orgPlanEntitlements[key]);
    }),
  ];
  return sql`INSERT INTO ${orgPlanEntitlements} (
    ${sql.join(columnNames, sql`, `)}
  ) SELECT ${sql.join(selectValues, sql`, `)}
  FROM (${parentOrgIds}) AS ${rowRef}
  WHERE true
  ON CONFLICT (${sql.identifier(orgPlanEntitlements.orgId.name)})
  DO UPDATE SET ${updateSet}`;
}

/** Bind this capability projection only to the actual organization UPDATE result. */
export function stripePlanEntitlementInsertSql(
  parentOrgIds: SQL,
  values: StripePlanEntitlementProjection,
  showUsagePack?: SQL,
): SQL {
  const snapshot = stripeSubscriptionSnapshotSql(values);
  return planEntitlementProjectionInsertSql(parentOrgIds, values, {
    rowAlias: "updated_plan_rows",
    showUsagePack,
    stripeSubscriptionId: snapshot.stripeSubscriptionId,
    sourceMetadata: snapshot.sourceMetadata,
    updateFromExcluded: true,
  });
}
