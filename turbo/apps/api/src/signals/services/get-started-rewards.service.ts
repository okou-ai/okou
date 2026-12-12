import {
  getStartedQuestKeySchema,
  type GetStartedClaim,
} from "@okouai/api-contracts/contracts/get-started";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";

export type GetStartedClaimRow = typeof getStartedClaims.$inferSelect;

export function getStartedUtcDay(at: Date): string {
  return at.toISOString().slice(0, 10);
}

export function getStartedClaimResponse(
  row: GetStartedClaimRow,
): GetStartedClaim {
  return {
    id: row.id,
    // Retired share receipts are never selected for a response.
    questKey: getStartedQuestKeySchema.parse(row.questKey),
    status: row.status,
    rewardAmount: row.rewardAmount,
    rewardTarget: row.rewardTarget,
    reason: row.reason,
    submittedAt: row.createdAt.toISOString(),
    grantedAt: row.grantedAt?.toISOString() ?? null,
    expiresAt: row.expiresAt?.toISOString() ?? null,
  };
}
