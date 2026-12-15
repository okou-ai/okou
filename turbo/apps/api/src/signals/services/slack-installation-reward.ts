import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { and, eq, getTableColumns, or, sql, SQL } from "drizzle-orm";
import { orgPlanEntitlementValues } from "./org-plan-entitlements.service";

export function slackRewardIdentity(
  orgId: string,
  userId: string,
  workspaceId: string,
  at: Date,
) {
  return {
    values: {
      orgId,
      actorUserId: userId,
      beneficiaryUserId: null,
      questKey: "slack" as const,
      sourceKey: workspaceId,
      rewardAmount: 0, // Unpriced activity. Paid receipts carry the actual credits.
      rewardTarget: "org" as const,
      completedAt: at,
      nextAttemptAt: at,
      createdAt: at,
      updatedAt: at,
    },
    where: and(
      eq(getStartedClaims.actorUserId, userId),
      eq(getStartedClaims.questKey, "slack"),
      eq(getStartedClaims.sourceKey, workspaceId),
    ),
    awardsWhere: or(
      eq(getStartedClaims.rewardKey, `slack:${workspaceId}`),
      and(
        eq(getStartedClaims.orgId, orgId),
        eq(getStartedClaims.questKey, "slack"),
        eq(getStartedClaims.status, "granted"),
      ),
    ),
    rewardKey: `slack:${workspaceId}`,
    conflict: {
      target: [
        getStartedClaims.actorUserId,
        getStartedClaims.questKey,
        getStartedClaims.sourceKey,
      ],
    },
  };
}

/** Persist completion with its source publication, before financial settlement. */
export function pendingSlackRewardSql(
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly workspaceId: string;
  },
  at: Date,
  source: SQL,
) {
  const reward = slackRewardIdentity(
    args.orgId,
    args.userId,
    args.workspaceId,
    at,
  );
  return sql`INSERT INTO ${getStartedClaims} (
    org_id, actor_user_id, quest_key, source_key, reward_amount, reward_target,
    completed_at, next_attempt_at, created_at, updated_at
  ) SELECT ${args.orgId}, ${args.userId}, 'slack', ${args.workspaceId},
      ${reward.values.rewardAmount}, 'org', ${sql.param(at, getStartedClaims.completedAt)},
      ${sql.param(at, getStartedClaims.nextAttemptAt)}, ${sql.param(at, getStartedClaims.createdAt)},
      ${sql.param(at, getStartedClaims.updatedAt)} FROM (${source}) AS completed_slack_source WHERE true
    ON CONFLICT (actor_user_id, quest_key, source_key) DO NOTHING RETURNING id`;
}

/** Initial values only; the owning command inserts these iff it created the wallet. */
export function slackRewardWalletEntitlement(orgId: string) {
  return orgPlanEntitlementValues(
    { orgId, tier: "limited-free-1", source: "org_metadata_migration" },
    { stripeSubscriptionId: null, sourceMetadata: {} },
  );
}

/** Insert initial entitlement columns iff the caller's wallet CTE inserted a new row. */
export function initialWalletEntitlementInsertSql(
  orgId: string,
  walletSource: SQL,
): SQL {
  const values = slackRewardWalletEntitlement(orgId);
  const columns = Object.entries(getTableColumns(orgPlanEntitlements));
  const fields = Object.entries(values)
    .filter(([, value]) => {
      return value !== undefined;
    })
    .map(([name, value]) => {
      const column = columns.find(([property]) => {
        return property === name;
      })?.[1];
      if (!column) {
        throw new Error(`Unknown initial wallet entitlement field: ${name}`);
      }
      return {
        column: sql.identifier(column.name),
        value: value instanceof SQL ? value : sql.param(value, column),
      };
    });
  // Drizzle's SELECT insert requires every column. Keep the original partial
  // list so omitted entitlement fields retain their real database defaults.
  return sql`INSERT INTO ${orgPlanEntitlements} (${sql.join(
    fields.map((field) => {
      return field.column;
    }),
    sql`, `,
  )})
    SELECT ${sql.join(
      fields.map((field) => {
        return field.value;
      }),
      sql`, `,
    )} FROM ${walletSource} WHERE true
    ON CONFLICT (org_id) DO NOTHING RETURNING org_id`;
}
