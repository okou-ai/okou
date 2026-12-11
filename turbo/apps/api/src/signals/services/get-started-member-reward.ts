import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { and, eq, isNull, notInArray } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import type { GetStartedClaimRow } from "./get-started-rewards.service";

/** The claim is still unresolved under the lease its redeemer observed. */
export function unresolvedClaimWhere(claim: GetStartedClaimRow) {
  return and(
    eq(getStartedClaims.id, claim.id),
    notInArray(getStartedClaims.status, ["granted", "ineligible", "rejected"]),
    claim.leaseId === null
      ? isNull(getStartedClaims.leaseId)
      : eq(getStartedClaims.leaseId, claim.leaseId),
  );
}

/**
 * Reads the organization wallet identity without a row lock. Member grants are
 * new rows with unique idempotency keys; settlement verifies its grant prefix
 * with xmin and an unseen-prefix probe, so a grant published concurrently is
 * ordered after that settlement rather than blocked by the wallet row.
 */
export function memberRewardWalletQuery(orgId: string) {
  return new QueryBuilder()
    .select({ orgId: orgMetadata.orgId })
    .from(orgMetadata)
    .where(eq(orgMetadata.orgId, orgId))
    .as("reward_wallet");
}
