import { uuid } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { and, eq, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";

export function feishuAccountOwnerCondition(identity: {
  readonly orgId: string;
  readonly userId: string;
}) {
  return and(
    eq(feishuOrgConnections.userId, identity.userId),
    eq(feishuOrgConnections.orgId, identity.orgId),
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
