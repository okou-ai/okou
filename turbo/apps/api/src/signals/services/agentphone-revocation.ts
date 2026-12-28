import { agentphoneConnectionCodes } from "@okouai/db/schema/agentphone-connection-code";
import { agentphoneUserLinks } from "@okouai/db/schema/agentphone-user-link";
import {
  whatsappConnectionCodes,
  whatsappUserLinks,
} from "@okouai/db/schema/whatsapp";
import { and, eq, lt, sql } from "drizzle-orm";
import { PgDialect } from "drizzle-orm/pg-core";

export interface PhoneOwner {
  readonly orgId: string;
  readonly userId: string;
}

/** Retire both transports and pending codes together. The cutoff keeps a
 * later membership's new links intact during reconciliation or webhook replay. */
export function phoneRevocationCtes(owner: PhoneOwner, before?: Date) {
  const dialect = new PgDialect();
  function remove(
    table:
      | typeof agentphoneConnectionCodes
      | typeof agentphoneUserLinks
      | typeof whatsappConnectionCodes
      | typeof whatsappUserLinks,
  ) {
    return dialect.buildDeleteQuery({
      table,
      where: and(
        eq(table.orgId, owner.orgId),
        eq(table.userId, owner.userId),
        before ? lt(table.createdAt, before) : undefined,
      ),
    });
  }
  return sql`removed_phone_codes AS (${remove(agentphoneConnectionCodes)}),
    removed_whatsapp_codes AS (${remove(whatsappConnectionCodes)}),
    removed_phone_links AS (${remove(agentphoneUserLinks)}),
    removed_whatsapp_links AS (${remove(whatsappUserLinks)})`;
}
