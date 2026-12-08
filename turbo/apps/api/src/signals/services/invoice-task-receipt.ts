import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { getStartedTaskPayments } from "@okouai/db/schema/get-started-task";
import { sql } from "drizzle-orm";

/** Called under the org wallet lock, before writing a task's credit lot. */
export function priorTaskReward(
  payment: typeof getStartedTaskPayments.$inferInsert,
  alternateKey?: string,
) {
  const keys = sql`(${payment.rewardKey},${alternateKey ?? payment.rewardKey})`;
  return sql`SELECT 1 FROM ${getStartedTaskPayments} WHERE org_id=${payment.orgId} AND quest_key=${payment.questKey}
    AND beneficiary_user_id IS NOT DISTINCT FROM ${payment.beneficiaryUserId ?? null} AND reward_key IN ${keys}
    UNION ALL SELECT 1 FROM ${getStartedClaims} WHERE org_id=${payment.orgId} AND quest_key=${payment.questKey} AND status='granted'
    AND ((reward_target='org' AND ${payment.beneficiaryUserId ?? null}::text IS NULL)
      OR (reward_target='user' AND beneficiary_user_id=${payment.beneficiaryUserId ?? null})) AND reward_key IN ${keys} LIMIT 1`;
}
