import { feishuAccountConnectorId } from "./feishu-account-owner";
import { connectors } from "@okouai/db/runtime/connector";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { secrets } from "@okouai/db/schema/secret";
import { and, count, eq, exists, gte, inArray, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";

import {
  feishuAccessTokenJoinCondition,
  feishuAccountCleanupCtes,
  feishuCustomConnectorJoinCondition,
  feishuDisconnectInstallationFilter,
  feishuEligibleAccountCondition,
  feishuEligibleConnectorColumns,
  type FeishuDisconnectArgs,
} from "./feishu-disconnect-plan";

/** Unlink first so account deletion cannot also update the same member via its FK. */
function feishuMemberDeletionPlan(args: FeishuDisconnectArgs) {
  const query = new QueryBuilder();
  const installations = query
    .select({ id: feishuOrgInstallations.id })
    .from(feishuOrgInstallations)
    .where(feishuDisconnectInstallationFilter(args));
  const memberCondition = and(
    inArray(feishuOrgConnections.installationId, installations),
    eq(feishuOrgConnections.userId, args.userId),
    eq(feishuOrgConnections.orgId, args.orgId),
  );
  const observed = query.$with("observed_feishu_members").as(
    query
      .select({
        id: feishuOrgConnections.id,
        connectorId: feishuOrgConnections.connectorId,
        feishuOpenId: feishuOrgConnections.feishuOpenId,
      })
      .from(feishuOrgConnections)
      .where(memberCondition),
  );
  const retainedMember = exists(
    query
      .select({ id: observed.id })
      .from(observed)
      .where(
        and(
          eq(feishuOrgConnections.id, observed.id),
          eq(feishuOrgConnections.feishuOpenId, observed.feishuOpenId),
          sql`${feishuOrgConnections.connectorId} IS NOT DISTINCT FROM ${observed.connectorId}`,
        ),
      ),
  );
  const removed = query.$with("removed_feishu_members", {
    id: feishuOrgConnections.id,
    connectorId: feishuOrgConnections.connectorId,
    feishuOpenId: feishuOrgConnections.feishuOpenId,
  })
    .as(sql`DELETE FROM ${feishuOrgConnections} WHERE ${and(memberCondition, retainedMember)}
    RETURNING id, connector_id, feishu_open_id`);
  return { observed, removed };
}

function feishuAccountDeletionPlan(
  args: FeishuDisconnectArgs,
  { observed, removed }: ReturnType<typeof feishuMemberDeletionPlan>,
) {
  const query = new QueryBuilder();
  // Multiple member rows are unlinked, but never choose an arbitrary account.
  const singleMember = eq(query.select({ total: count() }).from(observed), 1);
  const eligible = query.$with("eligible_feishu_account").as(
    query
      .select(feishuEligibleConnectorColumns)
      .from(connectors)
      .innerJoin(removed, eq(connectors.id, removed.connectorId))
      .innerJoin(observed, eq(removed.id, observed.id))
      .innerJoin(
        feishuOrgInstallations,
        and(
          feishuDisconnectInstallationFilter(args),
          eq(
            connectors.customConnectorId,
            feishuAccountConnectorId(args.orgId),
          ),
        ),
      )
      .innerJoin(orgCustomConnectors, feishuCustomConnectorJoinCondition())
      .innerJoin(secrets, feishuAccessTokenJoinCondition())
      .where(
        and(
          singleMember,
          eq(connectors.orgId, args.orgId),
          eq(connectors.userId, args.userId),
          eq(connectors.authMethod, "oauth"),
          eq(connectors.needsReconnect, false),
          eq(connectors.externalId, removed.feishuOpenId),
        ),
      ),
  );
  const accountCondition = feishuEligibleAccountCondition(
    query,
    args,
    eligible,
  );
  // Existing owner FKs cascade credentials and OAuth bindings. NO ACTION thread
  // references are removed in this same statement, before constraint checking.
  const deleted = query
    .$with("deleted_feishu_accounts", { id: connectors.id })
    .as(sql`DELETE FROM ${connectors} WHERE ${accountCondition} RETURNING id`);
  return { eligible, deleted };
}

/** Publish the exact member unlink and all dependent local cleanup together. */
export function feishuDisconnectPublicationSql(args: FeishuDisconnectArgs) {
  const query = new QueryBuilder();
  const members = feishuMemberDeletionPlan(args);
  const { observed, removed } = members;
  const { eligible, deleted } = feishuAccountDeletionPlan(args, members);
  const { cleared, discarded } = feishuAccountCleanupCtes(
    query,
    deleted,
    "feishu",
  );
  const membersUnchanged = or(
    eq(query.select({ total: count() }).from(removed), 0),
    eq(
      query.select({ total: count() }).from(removed),
      query.select({ total: count() }).from(observed),
    ),
  );
  const accountsComplete = eq(
    query.select({ total: count() }).from(deleted),
    query.select({ total: count() }).from(eligible),
  );
  return query
    .with(observed, removed, eligible, deleted, cleared, discarded)
    .select({ id: removed.id })
    .from(removed)
    .where(
      and(
        // A waiter may lose an observed member/account identity. Roll back all
        // earlier unlinking rather than report a partially disconnected user.
        eq(
          sql`1 / CASE WHEN ${and(membersUnchanged, accountsComplete)} THEN 1 ELSE 0 END`,
          1,
        ),
        gte(query.select({ total: count() }).from(cleared), 0),
        gte(query.select({ total: count() }).from(discarded), 0),
      ),
    )
    .getSQL();
}
