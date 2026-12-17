import { orgMetadataCanonicalWrites } from "@okouai/db/operations/org-metadata-canonical-write";
import { sql, type SQL } from "drizzle-orm";
import { PgDialect } from "drizzle-orm/pg-core";
import { initialWalletEntitlementInsertSql } from "./slack-installation-reward";

/** The original missing/denied outcome still publishes initial wallet metadata. */
export function tokenConnectionWalletClauses(orgId: string): SQL[] {
  const wallet = new PgDialect().buildInsertQuery({
    table: orgMetadataCanonicalWrites,
    values: [{ orgId: sql.param(orgId, orgMetadataCanonicalWrites.orgId) }],
    onConflict: sql`do nothing`,
    returning: [{ path: ["orgId"], field: orgMetadataCanonicalWrites.orgId }],
  });
  return [
    sql`token_wallet AS (${wallet})`,
    sql`token_wallet_entitlement AS (${initialWalletEntitlementInsertSql(orgId, sql`token_wallet`)})`,
  ];
}
