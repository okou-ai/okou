import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { getStartedTaskPayments } from "@okouai/db/schema/get-started-task";
import { sql } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";
import { scopedTaskRewardKey } from "./stripe-invoice-contract";

/** A completion may first be observed through an older invoice, before its advance offer settles. */
export function taskCompletionIdentity(
  orgId: string,
  userId: string | null,
  questKey: string,
  instance: string | null,
) {
  const scopedKey = scopedTaskRewardKey(orgId, userId, questKey, instance);
  return {
    id: uuidv5(`urn:okou:billing:task-completion:${scopedKey}`, uuidv5.URL),
    scopedKey,
    rawKey: instance,
  };
}

export interface TaskInvoicePayment {
  receipt: typeof getStartedTaskPayments.$inferInsert;
  completion: ReturnType<typeof taskCompletionIdentity>;
}

/** Called under the org wallet lock, before writing a task's credit lot. */
export function priorTaskReward({
  receipt: payment,
  completion,
}: TaskInvoicePayment) {
  const keys = sql`(${payment.rewardKey},${completion.scopedKey},${completion.rawKey ?? payment.rewardKey})`;
  return sql`SELECT 1 FROM ${getStartedTaskPayments} WHERE org_id=${payment.orgId} AND quest_key=${payment.questKey}
    AND beneficiary_user_id IS NOT DISTINCT FROM ${payment.beneficiaryUserId ?? null} AND (id=${completion.id}::uuid OR reward_key IN ${keys})
    UNION ALL SELECT 1 FROM ${getStartedClaims} WHERE org_id=${payment.orgId} AND quest_key=${payment.questKey} AND status='granted'
    AND ((reward_target='org' AND ${payment.beneficiaryUserId ?? null}::text IS NULL)
      OR (reward_target='user' AND beneficiary_user_id=${payment.beneficiaryUserId ?? null})) AND reward_key IN ${keys} LIMIT 1`;
}
