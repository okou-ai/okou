import {
  getStartedClaimSchema,
  getStartedQuestKeySchema,
  type GetStartedStatus,
} from "@okouai/api-contracts/contracts/get-started";
import { GET_STARTED_REWARDS } from "../../lib/get-started-constants";
import {
  getStartedTaskFacts as tasks,
  getStartedTaskPayments as payments,
} from "@okouai/db/schema/get-started-task";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { command } from "ccstate";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  and,
  or,
  eq,
  ne,
  lte,
  isNull,
  inArray,
  notExists,
  desc,
  notLike,
  sum,
  sql,
  not,
} from "drizzle-orm";
import { array, number, object, string } from "zod";
import {
  pgTextDecoder,
  nullableDriverValueDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import { checkinDays, checkinStatus } from "./daily-check-in.service";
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
    }),
  ),
  recent: array(getStartedClaimSchema),
});

interface TaskIdentity {
  userId: string;
  orgId: string;
  admin: boolean;
  showInvites: boolean;
}

function taskSources({ userId, orgId, admin }: TaskIdentity) {
  const db = new QueryBuilder();
  const owned = db.$with("owned_claims").as(
    db
      .select({
        id: getStartedClaims.id,
        questKey: getStartedClaims.questKey,
        sourceKey: getStartedClaims.sourceKey,
        rewardKey: getStartedClaims.rewardKey,
        rewardAmount: getStartedClaims.rewardAmount,
        orgId: getStartedClaims.orgId,
        rewardTarget: getStartedClaims.rewardTarget,
        createdAt: getStartedClaims.createdAt,
        grantedAt: getStartedClaims.grantedAt,
        expiresAt: getStartedClaims.expiresAt,
        status: getStartedClaims.status,
        completedAt: getStartedClaims.completedAt,
      })
      .from(getStartedClaims)
      .where(
        and(
          ne(getStartedClaims.questKey, "share"),
          or(
            eq(getStartedClaims.beneficiaryUserId, userId),
            admin
              ? and(
                  eq(getStartedClaims.questKey, "slack"),
                  eq(getStartedClaims.orgId, orgId),
                )
              : undefined,
          ),
        ),
      ),
  );
  const paid = db.$with("paid").as(
    db
      .select({
        id: owned.id,
        questKey: owned.questKey,
        rewardKey: owned.rewardKey,
        rewardAmount: owned.rewardAmount,
        orgId: owned.orgId,
        rewardTarget: owned.rewardTarget,
        createdAt: owned.createdAt,
        grantedAt: owned.grantedAt,
        expiresAt: owned.expiresAt,
        sourceEventId: sql`null::uuid`
          .mapWith(nullableDriverValueDecoder(tasks.id))
          .as("source_event_id"),
      })
      .from(owned)
      .where(eq(owned.status, "granted"))
      .unionAll(
        db
          .select({
            id: payments.id,
            questKey: payments.questKey,
            rewardKey: payments.rewardKey,
            rewardAmount: payments.credits,
            orgId: payments.orgId,
            rewardTarget:
              sql`case when ${isNull(payments.beneficiaryUserId)} then 'org' else 'user' end`.mapWith(
                getStartedClaims.rewardTarget,
              ),
            createdAt: payments.grantedAt,
            grantedAt: payments.grantedAt,
            expiresAt: payments.expiresAt,
            sourceEventId: payments.sourceEventId,
          })
          .from(payments)
          .where(
            or(
              eq(payments.beneficiaryUserId, userId),
              admin
                ? and(
                    isNull(payments.beneficiaryUserId),
                    eq(payments.orgId, orgId),
                  )
                : undefined,
            ),
          ),
      ),
  );
  const eventType = sql`${tasks.input}->>'type'`;
  const facts = db.$with("facts").as(
    db
      .select({ id: tasks.id, input: tasks.input })
      .from(tasks)
      .where(
        or(
          and(
            eq(tasks.userId, userId),
            ne(eventType, "slack.oauth-authorized"),
          ),
          admin
            ? and(
                eq(tasks.orgId, orgId),
                eq(eventType, "slack.oauth-authorized"),
              )
            : undefined,
        ),
      ),
  );

  return { owned, paid, facts };
}

type TaskSources = ReturnType<typeof taskSources>;

// Count one completion per reward key across legacy payments and recorded events.
function completedTasks({ paid, facts }: TaskSources) {
  const db = new QueryBuilder();
  const event = facts.input;
  const kind = sql`${event}->>'type'`;
  return db.$with("completions").as(
    db
      .select({ questKey: paid.questKey, rewardKey: paid.rewardKey })
      .from(paid)
      .where(
        and(
          notLike(paid.rewardKey, "[%"),
          notExists(
            db
              .select({ id: facts.id })
              .from(facts)
              .where(eq(facts.id, paid.sourceEventId)),
          ),
        ),
      )
      .union(
        db
          .select({
            questKey: sql`case ${kind}
            when 'connector.oauth-authorized' then 'connector'
            when 'slack.oauth-authorized' then 'slack'
            when 'imessage.identity-linked' then 'imessage'
            when 'workflow.run-completed' then 'workflow'
            when 'invitation.accepted' then 'invite' end`.mapWith(
              payments.questKey,
            ),
            rewardKey: sql`case ${kind}
            when 'connector.oauth-authorized' then 'connector:'||(${event}->>'userId')||':'||
              case when ${event}->'connector'->>'kind'='custom' then 'custom' else 'builtin:'||(${event}->'connector'->>'connectorSlug') end
            when 'slack.oauth-authorized' then 'slack:'||(${event}->>'workspaceId')
            when 'imessage.identity-linked' then 'imessage:'||(${event}->>'userId')||':agentphone-link'
            when 'workflow.run-completed' then 'workflow:'||(${event}->>'creatorUserId')
            when 'invitation.accepted' then 'invite:'||(${event}->>'inviteeUserId') end`.mapWith(
              nullableDriverValueDecoder(pgTextDecoder),
            ),
          })
          .from(facts)
          .where(
            and(
              inArray(kind, [
                "connector.oauth-authorized",
                "slack.oauth-authorized",
                "imessage.identity-linked",
                "workflow.run-completed",
                "invitation.accepted",
              ]),
              or(
                ne(kind, "invitation.accepted"),
                ne(sql`${event}->>'userId'`, sql`${event}->>'inviteeUserId'`),
              ),
            ),
          ),
      ),
  );
}

function pendingTasks({ owned, facts }: TaskSources, at: Date) {
  const db = new QueryBuilder();
  const event = facts.input;
  const kind = sql`${event}->>'type'`;
  const sameClaim = eq(sql`${event}->>'claimId'`, sql`${owned.id}::text`);
  const resolved = db
    .select({ id: facts.id })
    .from(facts)
    .where(
      and(
        sameClaim,
        inArray(kind, ["invitation.revoked", "invitation.accepted"]),
      ),
    );
  const latest = db
    .select({ input: event })
    .from(facts)
    .where(and(sameClaim, eq(kind, "invitation.status-observed")))
    .orderBy(desc(sql`${event}->>'occurredAt'`))
    .limit(1)
    .as("latest");
  const observation = sql`${latest.input}->'observation'`;
  const status = sql`${observation}->>'status'`;
  const closed = db
    .select({ input: latest.input })
    .from(latest)
    .where(
      or(
        eq(sql`${observation}->>'kind'`, "unavailable"),
        inArray(status, ["revoked", "expired"]),
        and(
          eq(status, "pending"),
          lte(
            sql`(${observation}->>'expiresAt')::timestamptz`,
            at.toISOString(),
          ),
        ),
      ),
    );

  // Evaluate each workflow history once, including retries with the same source event.
  const source = sql`${event}->>'sourceEventId'`;
  const active = db
    .select({ runId: activeAgentRuns.runId })
    .from(activeAgentRuns)
    .where(
      and(
        eq(activeAgentRuns.runId, sql`(${event}->>'runId')::uuid`),
        inArray(activeAgentRuns.status, ["pending", "running"]),
      ),
    );
  const started = inArray(kind, [
    "workflow.input-queued",
    "workflow.run-created",
  ]);
  const finished = sql`bool_or(case ${kind}
      when 'workflow.run-completed' then true
      when 'workflow.run-created' then ${notExists(active)}
      else false end)`;
  return db.$with("pending").as(
    db
      .select({ questKey: owned.questKey, sourceKey: owned.sourceKey })
      .from(owned)
      .where(
        and(
          inArray(owned.status, ["pending", "reviewing"]),
          isNull(owned.completedAt),
          notExists(resolved),
          notExists(closed),
        ),
      )
      .union(
        db
          .select({
            questKey: sql`'workflow'`.mapWith(payments.questKey),
            sourceKey: source.mapWith(pgTextDecoder),
          })
          .from(facts)
          .where(or(started, eq(kind, "workflow.run-completed")))
          .groupBy(source)
          .having(
            and(sql`bool_or(${started})`, or(isNull(source), not(finished))),
          ),
      ),
  );
}

function recentGrants(
  { paid }: TaskSources,
  { orgId, admin, showInvites }: TaskIdentity,
) {
  const db = new QueryBuilder();
  const recent = db
    .select()
    .from(paid)
    .where(
      and(
        eq(paid.orgId, orgId),
        admin && showInvites ? undefined : ne(paid.questKey, "invite"),
      ),
    )
    .orderBy(desc(paid.grantedAt), desc(paid.id))
    .limit(20)
    .as("recent");
  return db
    .select({
      recent: sql`coalesce(jsonb_agg(jsonb_build_object(
        'id',${recent.id},'questKey',${recent.questKey},'status','granted','reason',null,
        'rewardAmount',${recent.rewardAmount},'rewardTarget',${recent.rewardTarget},
        'submittedAt',to_char(${recent.createdAt},'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
        'grantedAt',to_char(${recent.grantedAt},'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
        'expiresAt',to_char(${recent.expiresAt},'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
      ) order by ${desc(recent.grantedAt)},${desc(recent.id)}),'[]')`
        .mapWith(zodDriverValueDecoder(summary.shape.recent))
        .as("grants"),
    })
    .from(recent)
    .as("history");
}

export const readGetStartedStatus$ = command(
  async (
    { get },
    identity: TaskIdentity,
    catalog: RewardCatalog,
    signal: AbortSignal,
  ): Promise<GetStartedStatus> => {
    const { userId, admin, showInvites } = identity;
    const at = nowDate();
    const db = get(db$);
    const sources = taskSources(identity);
    const { owned, paid, facts } = sources;
    const completions = completedTasks(sources);
    const pending = pendingTasks(sources, at);
    const grants = recentGrants(sources, identity);
    const keys = db.$with("quest_keys").as(
      db
        .select({ key: completions.questKey })
        .from(completions)
        .union(db.select({ key: pending.questKey }).from(pending))
        .union(db.select({ key: paid.questKey }).from(paid)),
    );
    const sameQuest = eq(paid.questKey, keys.key);
    const credits = db
      .select({ total: sum(paid.rewardAmount) })
      .from(paid)
      .where(sameQuest);
    const groups = db
      .select({
        groups: sql`coalesce(jsonb_agg(jsonb_build_object(
        'key', ${keys.key},
        'completed', ${db.$count(completions, eq(completions.questKey, keys.key))},
        'paid', ${db.$count(paid, sameQuest)},
        'credits', coalesce(${credits},0),
        'pending', ${db.$count(pending, eq(pending.questKey, keys.key))}
      )), '[]')`
          .mapWith(zodDriverValueDecoder(summary.shape.groups))
          .as("groups"),
      })
      .from(keys)
      .as("progress");
    const day = getStartedUtcDay(at);
    const days = checkinDays(userId, day);
    const history = db
      .select({ day: days.day })
      .from(days)
      .orderBy(desc(days.day));
    const progressQuery = db
      .with(owned, paid, facts, completions, pending, keys)
      .select({
        checkinDays: sql`array${history}`.mapWith(
          zodDriverValueDecoder(array(string())),
        ),
        groups: groups.groups,
        recent: grants.recent,
      })
      .from(groups)
      .crossJoin(grants);
    const [row] = await progressQuery;
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Task progress query returned no summary");
    }
    const checkin = checkinStatus(day, row.checkinDays);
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
            rewardAmount: catalog.rewards[key],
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
