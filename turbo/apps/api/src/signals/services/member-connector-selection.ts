import { customConnectorVisibleTo } from "./custom-connector-access";
import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { orgCustomConnectorOauthConfigs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import {
  and,
  asc,
  eq,
  exists,
  gt,
  isNotNull,
  isNull,
  or,
  sql,
  type SQL,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { unknown as zUnknown } from "zod";

import {
  pgTextDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { contextJsonProjection } from "./context-rowset";
import {
  customConnectorExecutionDefinitionSelection,
  customConnectorExecutionOAuthSelection,
} from "./custom-connector-definition-selection";

export interface ConnectorMember {
  readonly orgId: string;
  readonly userId: string;
}

export const memberConnectorRuleColumns = Object.freeze({
  permission: connectorPermissionGrants.permission,
  action: connectorPermissionGrants.action,
  expiresAt: connectorPermissionGrants.expiresAt,
});

/** The storage identity is a connector target, never an Agent or account. */
export function memberConnectorPermissionColumns() {
  return {
    connectorSlug:
      sql`CASE WHEN ${connectorPermissionGrants.connectorSlug} IS NOT NULL
      THEN ${connectorPermissionGrants.connectorSlug}
      ELSE 'custom_connector_' || replace(${connectorPermissionGrants.customConnectorId}::text, '-', '') END`.mapWith(
        pgTextDecoder,
      ),
    ...memberConnectorRuleColumns,
  };
}

export function activeMemberConnectorPermissionCondition(
  owner: ConnectorMember,
  at: Date,
) {
  return and(
    eq(connectorPermissionGrants.orgId, owner.orgId),
    eq(connectorPermissionGrants.userId, owner.userId),
    or(
      isNull(connectorPermissionGrants.expiresAt),
      gt(connectorPermissionGrants.expiresAt, at),
    ),
  );
}

/** Pure builders share the existing bootstrap capture and its decoders. */
export function memberConnectorSelectionQueries(
  owner: ConnectorMember,
  at: Date,
  onDemandConnectorSkills: SQL.Aliased,
) {
  const builder = new QueryBuilder();
  const ownedAccount = and(
    eq(connectors.orgId, owner.orgId),
    eq(connectors.userId, owner.userId),
  );
  const definitionColumns = customConnectorExecutionDefinitionSelection();
  const oauthColumns = customConnectorExecutionOAuthSelection();
  const custom = builder
    .select({
      payload: sql`jsonb_build_object(
      'connector', ${contextJsonProjection(definitionColumns)},
      'skillPublication', CASE WHEN ${onDemandConnectorSkills} THEN NULL
        WHEN ${isNotNull(orgCustomConnectors.skillMarkdown)}
        THEN ${contextJsonProjection(customSkillPublicationColumns)} END,
      'oauthConfig', CASE WHEN ${orgCustomConnectorOauthConfigs.connectorId} IS NULL THEN NULL ELSE ${contextJsonProjection(oauthColumns)} END)`
        .mapWith(zodDriverValueDecoder(zUnknown()))
        .as("payload"),
    })
    .from(orgCustomConnectors)
    .leftJoin(
      orgCustomConnectorOauthConfigs,
      and(
        eq(orgCustomConnectorOauthConfigs.connectorId, orgCustomConnectors.id),
        eq(orgCustomConnectorOauthConfigs.orgId, orgCustomConnectors.orgId),
      ),
    )
    .where(
      and(
        eq(orgCustomConnectors.orgId, owner.orgId),
        customConnectorVisibleTo(owner.userId),
        eq(orgCustomConnectors.enabled, true),
        exists(
          builder
            .select({ id: connectors.id })
            .from(connectors)
            .where(
              and(
                ownedAccount,
                eq(connectors.customConnectorId, orgCustomConnectors.id),
              ),
            ),
        ),
      ),
    );
  const permissionColumns = memberConnectorPermissionColumns();
  const permissions = builder
    .select({
      payload:
        sql`${contextJsonProjection(memberConnectorRuleColumns)} || jsonb_build_object('connectorSlug', ${permissionColumns.connectorSlug})`
          .mapWith(zodDriverValueDecoder(zUnknown()))
          .as("payload"),
    })
    .from(connectorPermissionGrants)
    .where(activeMemberConnectorPermissionCondition(owner, at))
    .orderBy(
      asc(connectorPermissionGrants.connectorSlug),
      asc(connectorPermissionGrants.customConnectorId),
      asc(connectorPermissionGrants.permission),
    );
  return { custom, permissions };
}

export const customSkillPublicationColumns = Object.freeze({
  bundle: orgCustomConnectors.skillContentBundle,
});
