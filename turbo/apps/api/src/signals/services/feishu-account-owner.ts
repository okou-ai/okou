import { uuid } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { and, eq, exists, isNull, or, sql } from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";

/** The installation fallback exists only for draining API writers. */
export function feishuAccountOwnerCondition(identity: {
  readonly orgId: string;
  readonly userId: string;
}) {
  const legacyInstallation = alias(
    feishuOrgInstallations,
    "legacy_feishu_account_installation",
  );
  return and(
    eq(feishuOrgConnections.userId, identity.userId),
    or(
      eq(feishuOrgConnections.orgId, identity.orgId),
      and(
        isNull(feishuOrgConnections.orgId),
        exists(
          new QueryBuilder()
            .select({ id: legacyInstallation.id })
            .from(legacyInstallation)
            .where(
              and(
                eq(legacyInstallation.id, feishuOrgConnections.installationId),
                eq(legacyInstallation.orgId, identity.orgId),
              ),
            ),
        ),
      ),
    ),
  );
}

/** Managed definitions are local to the account's org, never the bot owner's. */
export function feishuAccountConnectorId(orgId: string) {
  return sql`(${new QueryBuilder()
    .select({ id: orgCustomConnectors.id })
    .from(orgCustomConnectors)
    .where(
      and(
        eq(orgCustomConnectors.orgId, orgId),
        eq(
          orgCustomConnectors.slug,
          sql`'_' || ${feishuOrgInstallations.platform} || '-' || ${feishuOrgInstallations.id}::text`,
        ),
      ),
    )})`.mapWith(zodDriverValueDecoder(uuid().nullable()));
}
