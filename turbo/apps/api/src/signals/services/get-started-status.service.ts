import { env } from "../../lib/env";
import {
  getStartedClaimSchema,
  getStartedQuestKeySchema,
  type GetStartedStatus,
} from "@okouai/api-contracts/contracts/get-started";
import { GET_STARTED_REWARDS } from "../../lib/get-started-constants";
import {
  getStartedTaskFacts,
  getStartedTaskPayments,
} from "@okouai/db/schema/get-started-task";
import { billingTaskInvoiceOffers } from "@okouai/db/schema/billing-invoice-grant";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { agentRuns } from "@okouai/db/schema/agent-run";
import { command } from "ccstate";
import { sql } from "drizzle-orm";
import { array, number, object } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { rawSqlReadDb$ } from "../external/db";
import { dailyCheckinStatus$ } from "./daily-check-in.service";
import { getStartedUtcDay } from "./get-started-rewards.service";
import type { RewardCatalog } from "./reward-catalog";

const summary = object({
  groups: array(
    object({
      key: getStartedQuestKeySchema,
      completed: number(),
      paid: number(),
      credits: number(),
      pending: number(),
      offer: number(),
      offeredCount: number(),
      covered: number(),
    }),
  ),
  recent: array(getStartedClaimSchema),
});

function advertisedCredits(
  offer: { covered: number; offer: number; offeredCount: number } | undefined,
  rule: { readonly amount: number; readonly limit: number | null },
  catalogAmount: number | undefined,
) {
  if (offer && offer.offeredCount > 0) {
    return offer.offer;
  }
  if (catalogAmount !== undefined) {
    return catalogAmount;
  }
  const mode = env("OKOU_TASK_INVOICE_OFFERS_ONLY");
  if (
    mode === "true" ||
    (mode === "capped-tasks" && rule.limit !== null) ||
    (offer?.covered ?? 0) > 0
  ) {
    return offer?.offer ?? 0;
  }
  return rule.amount;
}

export const readGetStartedStatus$ = command(
  async (
    { get, set },
    identity: {
      userId: string;
      orgId: string;
      admin: boolean;
      showInvites: boolean;
    },
    catalog: RewardCatalog | null,
    signal: AbortSignal,
  ): Promise<GetStartedStatus> => {
    const { userId, orgId, admin, showInvites } = identity;
    const at = nowDate();
    const db = get(rawSqlReadDb$);
    const [checkin, result] = await Promise.all([
      set(dailyCheckinStatus$, userId, getStartedUtcDay(at), signal),
      db.execute(sql`WITH owned_claims AS (
      SELECT * FROM ${getStartedClaims} WHERE quest_key <> 'share' AND (
        beneficiary_user_id=${userId} OR (quest_key='slack' AND org_id=${orgId} AND ${admin}))
    ), paid AS (
      SELECT id,quest_key,reward_key,reward_amount,org_id,reward_target,created_at,granted_at,expires_at,NULL::uuid AS source_event_id
        FROM owned_claims WHERE status='granted'
      UNION ALL
      SELECT id,quest_key,reward_key,credits,org_id,CASE WHEN beneficiary_user_id IS NULL THEN 'org' ELSE 'user' END,
        granted_at,granted_at,expires_at,source_event_id FROM ${getStartedTaskPayments}
        WHERE beneficiary_user_id=${userId} OR (beneficiary_user_id IS NULL AND org_id=${orgId} AND ${admin})
    ), latest_offers AS (
      SELECT DISTINCT ON (reward_key) reward_key,quest_key,credits,withdrawn,created_at,invoice_id,expires_at,org_id,user_id
      FROM ${billingTaskInvoiceOffers} WHERE org_id=${orgId}
        AND (user_id=${userId} OR (user_id IS NULL AND ${admin}))
      ORDER BY reward_key,created_at DESC,invoice_id DESC
    ), offers AS (
      SELECT * FROM latest_offers o WHERE NOT withdrawn AND credits>0 AND (expires_at IS NULL OR expires_at>${at.toISOString()}::timestamp)
        AND NOT EXISTS (SELECT 1 FROM paid p WHERE p.org_id=o.org_id AND p.quest_key=o.quest_key AND
          ((o.user_id IS NULL AND p.reward_target='org') OR (o.user_id IS NOT NULL AND p.reward_target='user')) AND
          (p.reward_key=o.reward_key OR p.reward_key=o.reward_key::jsonb->>3))
    ), facts AS (
      SELECT id, input AS e FROM ${getStartedTaskFacts}
      WHERE (user_id=${userId} AND input->>'type'<>'slack.oauth-authorized') OR
        (org_id=${orgId} AND ${admin} AND input->>'type'='slack.oauth-authorized')
    ), completions AS (
      SELECT quest_key,reward_key FROM paid WHERE left(reward_key,1) <> '[' AND NOT EXISTS (SELECT 1 FROM facts WHERE facts.id=paid.source_event_id)
      UNION
      SELECT CASE e->>'type' WHEN 'connector.oauth-authorized' THEN 'connector' WHEN 'slack.oauth-authorized' THEN 'slack'
        WHEN 'imessage.identity-linked' THEN 'imessage' WHEN 'workflow.run-completed' THEN 'workflow' WHEN 'invitation.accepted' THEN 'invite' END,
        CASE e->>'type'
          WHEN 'connector.oauth-authorized' THEN 'connector:'||(e->>'userId')||':'||CASE WHEN e->'connector'->>'kind'='custom' THEN 'custom' ELSE 'builtin:'||(e->'connector'->>'connectorSlug') END
          WHEN 'slack.oauth-authorized' THEN 'slack:'||(e->>'workspaceId')
          WHEN 'imessage.identity-linked' THEN 'imessage:'||(e->>'userId')||':agentphone-link'
          WHEN 'workflow.run-completed' THEN 'workflow:'||(e->>'creatorUserId')
          WHEN 'invitation.accepted' THEN 'invite:'||(e->>'inviteeUserId') END
        FROM facts WHERE e->>'type' IN ('connector.oauth-authorized','slack.oauth-authorized','imessage.identity-linked','workflow.run-completed','invitation.accepted')
          AND (e->>'type'<>'invitation.accepted' OR e->>'userId'<>e->>'inviteeUserId')
    ), pending AS (
      SELECT quest_key,source_key FROM owned_claims AS c WHERE status IN ('pending','reviewing') AND completed_at IS NULL
        AND NOT EXISTS(SELECT 1 FROM facts WHERE e->>'claimId'=c.id::text AND e->>'type' IN ('invitation.revoked','invitation.accepted'))
        AND NOT EXISTS (SELECT 1 FROM (SELECT e->'observation' AS o FROM facts
          WHERE e->>'claimId'=c.id::text AND e->>'type'='invitation.status-observed' ORDER BY e->>'occurredAt' DESC LIMIT 1) latest
          WHERE o->>'kind'='unavailable' OR o->>'status' IN ('revoked','expired') OR (o->>'status'='pending' AND (o->>'expiresAt')::timestamptz<=${at.toISOString()}::timestamptz))
      UNION
      SELECT 'workflow',e->>'sourceEventId' FROM facts WHERE e->>'type' IN ('workflow.input-queued','workflow.run-created')
        AND NOT EXISTS(SELECT 1 FROM facts AS stage WHERE stage.e->>'sourceEventId'=facts.e->>'sourceEventId' AND (
          stage.e->>'type'='workflow.run-completed' OR (stage.e->>'type'='workflow.run-created' AND
          NOT EXISTS(SELECT 1 FROM ${agentRuns} WHERE id=(stage.e->>'runId')::uuid AND status IN ('pending','running')))))
    ), keys AS (SELECT quest_key FROM completions UNION SELECT quest_key FROM pending UNION SELECT quest_key FROM latest_offers UNION SELECT quest_key FROM paid),
    recent AS (SELECT * FROM paid WHERE org_id=${orgId} AND (quest_key<>'invite' OR (${admin} AND ${showInvites})) ORDER BY granted_at DESC,id DESC LIMIT 20)
    SELECT COALESCE((SELECT jsonb_agg(jsonb_build_object('key',quest_key,
      'completed',(SELECT count(*) FROM completions c WHERE c.quest_key=k.quest_key),
      'paid',(SELECT count(*) FROM paid p WHERE p.quest_key=k.quest_key),
      'credits',COALESCE((SELECT sum(reward_amount) FROM paid p WHERE p.quest_key=k.quest_key),0),
      'covered',(SELECT count(*) FROM latest_offers o WHERE o.quest_key=k.quest_key) +
        (SELECT count(*) FROM paid p WHERE p.org_id=${orgId} AND p.quest_key=k.quest_key AND left(p.reward_key,1)='['),
      'offer',COALESCE((SELECT credits FROM offers o WHERE o.quest_key=k.quest_key ORDER BY created_at DESC,invoice_id DESC LIMIT 1),0),
      'offeredCount',(SELECT count(*) FROM offers o WHERE o.quest_key=k.quest_key),
      'pending',(SELECT count(*) FROM pending p WHERE p.quest_key=k.quest_key))) FROM keys k),'[]') AS groups,
      COALESCE((SELECT jsonb_agg(jsonb_build_object('id',id,'questKey',quest_key,'status','granted','reason',NULL,
      'rewardAmount',reward_amount,'rewardTarget',reward_target,'submittedAt',to_char(created_at,'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
      'grantedAt',to_char(granted_at,'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),'expiresAt',to_char(expires_at,'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')) ORDER BY granted_at DESC,id DESC) FROM recent),'[]') AS recent`),
    ]);
    signal.throwIfAborted();
    const [row] = parseRawRows(summary, result);
    if (!row) {
      throw new Error("Task progress query returned no summary");
    }
    return {
      serverNow: at.toISOString(),
      nextResetAt: new Date(
        Date.parse(checkin.utcDay) + 86_400_000,
      ).toISOString(),
      claimedToday: checkin.checkedInToday,
      checkinStreak: checkin.streak,
      recentGrants: row.recent,
      quests: getStartedQuestKeySchema.options
        .filter((key) => {
          return (
            (key !== "invite" || (admin && showInvites)) &&
            (key !== "slack" || admin)
          );
        })
        .map((key) => {
          const rule = GET_STARTED_REWARDS[key];
          const group = row.groups.find((g) => {
            return g.key === key;
          });
          const completedCount =
            key === "checkin"
              ? Number(checkin.checkedInToday)
              : Math.min(group?.completed ?? 0, rule.limit ?? Infinity);
          return {
            key,
            rewardAmount: advertisedCredits(group, rule, catalog?.rewards[key]),
            offeredCount: group?.offeredCount ?? 0,
            rewardTarget: rule.target,
            limit: rule.limit,
            claimedCount: group?.paid ?? 0,
            completedCount,
            earnedCredits: group?.credits ?? 0,
            pendingCount: group?.pending ?? 0,
            canEarnMore:
              key === "checkin"
                ? !checkin.checkedInToday
                : rule.limit === null || completedCount < rule.limit,
          };
        }),
    };
  },
);
