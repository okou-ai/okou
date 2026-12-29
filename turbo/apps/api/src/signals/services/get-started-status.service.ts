import {
  getStartedClaimSchema,
  getStartedQuestKeySchema,
  type GetStartedStatus,
  type GetStartedQuestKey,
  type GetStartedProgress,
} from "@okouai/api-contracts/contracts/get-started";
import {
  getStartedTaskFacts as tasks,
  getStartedTaskPayments as payments,
} from "@okouai/db/schema/get-started-task";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { agentphoneUserLinks } from "@okouai/db/schema/agentphone-user-link";
import { dailyCheckIns } from "@okouai/db/schema/daily-check-in";
import { optionalEnv } from "../../lib/env";
import { command } from "ccstate";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import {
  type SQL,
  and,
  or,
  eq,
  ne,
  lt,
  lte,
  isNull,
  inArray,
  notExists,
  exists,
  desc,
  notLike,
  sum,
  sql,
  not,
} from "drizzle-orm";
import { array, number, object, string } from "zod";
import {
  pgTextDecoder,
  pgBooleanDecoder,
  nullableDriverValueDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import { checkinDays, checkinStatus } from "./daily-check-in.service";
import { getStartedUtcDay } from "./get-started-rewards.service";
import { artifactRewardsEnabled, type RewardCatalog } from "./reward-catalog";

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

const eventType = sql`${tasks.input}->>'type'`;

function factScope({ userId, orgId, admin }: TaskIdentity) {
  return or(
    and(eq(tasks.userId, userId), ne(eventType, "slack.oauth-authorized")),
    admin
      ? and(eq(tasks.orgId, orgId), eq(eventType, "slack.oauth-authorized"))
      : undefined,
  );
}

function slackClaim(orgId: string | typeof tasks.orgId, teamKey?: SQL) {
  return new QueryBuilder()
    .select({ id: getStartedClaims.id })
    .from(getStartedClaims)
    .where(
      and(
        or(
          eq(getStartedClaims.orgId, orgId),
          teamKey ? eq(getStartedClaims.rewardKey, teamKey) : undefined,
        ),
        eq(getStartedClaims.questKey, "slack"),
        eq(getStartedClaims.status, "granted"),
      ),
    );
}

function slackPaymentForOrg(orgId: string | typeof tasks.orgId) {
  return new QueryBuilder()
    .select({ id: payments.sourceEventId })
    .from(payments)
    .where(and(eq(payments.orgId, orgId), eq(payments.questKey, "slack")))
    .limit(1);
}

// A reinstall cannot transfer the messaging choice. The invoice identifies the
// winning authorization. While it is pending, use the first fact in scan order.
function slackByActor(userId: string) {
  const db = new QueryBuilder();
  // Either the Okou workspace or the Slack team can have used its slot.
  const earlier = alias(tasks, "earlier_installation");
  const teamId = sql`${tasks.input}->>'workspaceId'`;
  const prior = db
    .select({ id: earlier.id })
    .from(earlier)
    .where(
      and(
        eq(sql`${earlier.input}->>'type'`, "slack.oauth-authorized"),
        lt(earlier.sequence, tasks.sequence),
        or(
          eq(earlier.orgId, tasks.orgId),
          eq(sql`${earlier.input}->>'workspaceId'`, teamId),
        ),
      ),
    );
  const payment = slackPaymentForOrg(tasks.orgId);
  const recorded = db
    .select({ id: tasks.id })
    .from(tasks)
    .where(
      and(
        eq(tasks.userId, userId),
        eq(eventType, "slack.oauth-authorized"),
        notExists(slackClaim(tasks.orgId, sql`'slack:' || (${teamId})`)),
        sql`coalesce(${payment} = ${tasks.id}, ${notExists(prior)})`,
      ),
    );
  const legacy = db
    .select({ id: getStartedClaims.id })
    .from(getStartedClaims)
    .where(
      and(
        eq(getStartedClaims.actorUserId, userId),
        eq(getStartedClaims.questKey, "slack"),
        eq(getStartedClaims.status, "granted"),
      ),
    );
  return anyMatch(exists(recorded), exists(legacy));
}

function linkChecks({ userId, orgId, admin }: TaskIdentity) {
  const db = new QueryBuilder();
  const shared = artifactRewardsEnabled();
  const installed = exists(
    db
      .select({ orgId: slackOrgInstallations.orgId })
      .from(slackOrgInstallations)
      .where(eq(slackOrgInstallations.orgId, orgId)),
  );
  return {
    slackByActor: shared
      ? slackByActor(userId)
      : sql`false`.mapWith(pgBooleanDecoder),
    slackUnavailable: admin
      ? sql`${or(
          installed,
          shared ? exists(slackClaim(orgId)) : undefined,
          shared ? exists(slackPaymentForOrg(orgId)) : undefined,
        )}`.mapWith(pgBooleanDecoder)
      : sql`false`.mapWith(pgBooleanDecoder),
    phoneLinked: exists(
      db
        .select({ userId: agentphoneUserLinks.userId })
        .from(agentphoneUserLinks)
        .where(
          and(
            eq(agentphoneUserLinks.userId, userId),
            eq(agentphoneUserLinks.orgId, orgId),
          ),
        ),
    ).mapWith(pgBooleanDecoder),
  };
}

function visibleTasks(
  { admin, showInvites }: TaskIdentity,
  phoneDone: boolean,
  links: {
    slackByActor: boolean;
    slackUnavailable: boolean;
    slackPaid?: boolean;
  },
) {
  const phoneAvailable =
    phoneDone || optionalEnv("AGENTPHONE_PHONE_NUMBER") !== undefined;
  const keys: GetStartedQuestKey[] = [];
  let offersSlackAlternative = false;
  if (artifactRewardsEnabled()) {
    keys.push("presentation", "website");
    const slackAvailable = admin && !links.slackUnavailable;
    if (links.slackByActor && (!phoneDone || links.slackPaid)) {
      keys.push("slack");
    } else if (phoneAvailable) {
      keys.push("imessage");
      offersSlackAlternative = !phoneDone && slackAvailable;
    } else if (slackAvailable) {
      keys.push("slack");
    }
  } else {
    keys.push("connector");
    if (admin) {
      keys.push("slack");
    }
    if (phoneAvailable) {
      keys.push("imessage");
    }
  }
  keys.push("workflow");
  if (admin && showInvites) {
    keys.push("invite");
  }
  keys.push("checkin");
  return { keys, offersSlackAlternative };
}

function claimScope({ userId, orgId, admin }: TaskIdentity) {
  return or(
    eq(getStartedClaims.beneficiaryUserId, userId),
    admin
      ? and(
          eq(getStartedClaims.questKey, "slack"),
          eq(getStartedClaims.orgId, orgId),
        )
      : undefined,
  );
}

function paymentScope({ userId, orgId, admin }: TaskIdentity) {
  return or(
    eq(payments.beneficiaryUserId, userId),
    admin
      ? and(isNull(payments.beneficiaryUserId), eq(payments.orgId, orgId))
      : undefined,
  );
}

function taskSources(identity: TaskIdentity) {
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
      .where(and(ne(getStartedClaims.questKey, "share"), claimScope(identity))),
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
          .where(paymentScope(identity)),
      ),
  );
  const facts = db
    .$with("facts")
    .as(
      db
        .select({ id: tasks.id, input: tasks.input })
        .from(tasks)
        .where(factScope(identity)),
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
            when 'artifact.created' then ${event}->>'kind'
            when 'connector.oauth-authorized' then 'connector'
            when 'slack.oauth-authorized' then 'slack'
            when 'imessage.identity-linked' then 'imessage'
            when 'workflow.run-completed' then 'workflow'
            when 'invitation.accepted' then 'invite' end`.mapWith(
              payments.questKey,
            ),
            rewardKey: sql`case ${kind}
            when 'artifact.created' then (${event}->>'kind')||':'||(${event}->>'userId')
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
                "artifact.created",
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

function anyMatch(first: SQL, second: SQL) {
  return sql`${or(first, second)}`.mapWith(pgBooleanDecoder);
}

function messagingChoice(
  key: GetStartedQuestKey,
  offersSlackAlternative: boolean,
) {
  return key === "imessage" && offersSlackAlternative
    ? { offersSlackAlternative }
    : {};
}

function statusTasks(
  identity: TaskIdentity,
  row: {
    phoneLinked: boolean;
    slackByActor: boolean;
    slackUnavailable: boolean;
    groups: { key: GetStartedQuestKey; completed: number; paid: number }[];
  },
) {
  const phoneDone =
    row.phoneLinked ||
    row.groups.some((g) => {
      return g.key === "imessage" && g.completed > 0;
    });
  const choice = visibleTasks(identity, phoneDone, {
    slackUnavailable: row.slackUnavailable,
    slackByActor: row.slackByActor,
    // Linking the phone later must not hide a settled Slack reward.
    slackPaid: row.groups.some((group) => {
      return group.key === "slack" && group.paid > 0;
    }),
  });

  return {
    ...choice,
    slackDone: artifactRewardsEnabled()
      ? row.slackByActor
      : row.slackUnavailable,
  };
}

function slackProgress(
  links: ReturnType<typeof linkChecks>,
  admin: boolean,
  completed: (key: GetStartedQuestKey, kind: string) => SQL,
) {
  if (artifactRewardsEnabled()) {
    return links.slackByActor;
  }
  return admin
    ? anyMatch(
        links.slackUnavailable,
        completed("slack", "slack.oauth-authorized"),
      )
    : sql`false`.mapWith(pgBooleanDecoder);
}

// Probe the indexed source tables directly so a matching event can stop each
// search. Pending runs, invitation observations and reward amounts are panel data.
export const readGetStartedProgress$ = command(
  async (
    { get },
    identity: TaskIdentity,
    signal: AbortSignal,
  ): Promise<GetStartedProgress> => {
    const db = get(db$);
    const { userId, admin, showInvites } = identity;

    const day = getStartedUtcDay(nowDate());
    const links = linkChecks(identity);
    const completed = (key: GetStartedQuestKey, kind: string) => {
      const recorded = db
        .select({ id: tasks.id })
        .from(tasks)
        .where(
          and(
            key === "slack"
              ? eq(tasks.orgId, identity.orgId)
              : eq(tasks.userId, userId),
            eq(eventType, kind),
            kind === "artifact.created"
              ? eq(sql`${tasks.input}->>'kind'`, key)
              : undefined,
            key === "invite"
              ? ne(
                  sql`${tasks.input}->>'userId'`,
                  sql`${tasks.input}->>'inviteeUserId'`,
                )
              : undefined,
          ),
        );
      const legacy = db
        .select({ id: getStartedClaims.id })
        .from(getStartedClaims)
        .where(
          and(
            claimScope(identity),
            eq(getStartedClaims.questKey, key),
            eq(getStartedClaims.status, "granted"),
            notLike(getStartedClaims.rewardKey, "[%"),
          ),
        );
      // Only payments without a visible source fact can supply an extra completion.
      const invoice = db
        .select({ id: payments.id })
        .from(payments)
        .where(
          and(
            paymentScope(identity),
            eq(payments.questKey, key),
            notLike(payments.rewardKey, "[%"),
            notExists(
              db
                .select({ id: tasks.id })
                .from(tasks)
                .where(
                  and(
                    eq(tasks.id, payments.sourceEventId),
                    factScope(identity),
                  ),
                ),
            ),
          ),
        );
      return exists(recorded.unionAll(legacy).unionAll(invoice)).mapWith(
        pgBooleanDecoder,
      );
    };
    const [done] = await db
      .select({
        connector: completed("connector", "connector.oauth-authorized"),
        presentation: completed("presentation", "artifact.created"),
        website: completed("website", "artifact.created"),
        workflow: completed("workflow", "workflow.run-completed"),
        slackUnavailable: links.slackUnavailable,
        slack: slackProgress(links, admin, completed),
        invite:
          admin && showInvites
            ? completed("invite", "invitation.accepted")
            : sql`false`.mapWith(pgBooleanDecoder),
        imessage: anyMatch(
          links.phoneLinked,
          completed("imessage", "imessage.identity-linked"),
        ),
        checkin: anyMatch(
          exists(
            db
              .select({ day: dailyCheckIns.utcDay })
              .from(dailyCheckIns)
              .where(
                and(
                  eq(dailyCheckIns.userId, userId),
                  eq(dailyCheckIns.utcDay, day),
                ),
              ),
          ),
          exists(
            db
              .select({ id: getStartedClaims.id })
              .from(getStartedClaims)
              .where(
                and(
                  eq(getStartedClaims.actorUserId, userId),
                  eq(getStartedClaims.questKey, "checkin"),
                  eq(getStartedClaims.status, "granted"),
                  eq(getStartedClaims.sourceKey, day),
                ),
              ),
          ),
        ),
      })
      .from(sql`(values (1)) as entry`);
    signal.throwIfAborted();
    if (!done) {
      throw new Error("Missing task progress");
    }
    const { keys } = visibleTasks(identity, done.imessage, {
      slackUnavailable: done.slackUnavailable,
      slackByActor: done.slack,
    });
    return {
      completed: keys.filter((key) => {
        return done[key];
      }).length,
      total: keys.length,
    };
  },
);

export const readGetStartedStatus$ = command(
  async (
    { get },
    identity: TaskIdentity,
    catalog: RewardCatalog,
    signal: AbortSignal,
  ): Promise<GetStartedStatus> => {
    const { userId } = identity;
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
        ...linkChecks(identity),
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
    const {
      keys: visible,
      offersSlackAlternative,
      slackDone,
    } = statusTasks(identity, row);
    const quests = visible.map((key) => {
      const limit = key === "checkin" ? null : catalog.limits[key];
      const rewardAmount = catalog.rewards[key];
      if (limit === undefined || rewardAmount === undefined) {
        throw new Error("Missing terms for visible task");
      }
      const group = row.groups.find((g) => {
        return g.key === key;
      });
      const linked =
        (key === "slack" && slackDone) ||
        (key === "imessage" && row.phoneLinked);
      const completedCount =
        key === "checkin"
          ? Number(checkin.checkedInToday)
          : Math.min(
              Math.max(group?.completed ?? 0, Number(linked)),
              limit ?? Infinity,
            );
      return {
        key,
        ...messagingChoice(key, offersSlackAlternative),
        rewardAmount,
        rewardTarget: key === "slack" ? ("org" as const) : ("user" as const),
        limit,
        claimedCount: group?.paid ?? 0,
        completedCount,
        earnedCredits: group?.credits ?? 0,
        pendingCount: group?.pending ?? 0,
        canEarnMore:
          key === "checkin"
            ? !checkin.checkedInToday
            : limit === null || completedCount < limit,
      };
    });
    return {
      serverNow: at.toISOString(),
      nextResetAt: new Date(
        Date.parse(checkin.utcDay) + 86_400_000,
      ).toISOString(),
      claimedToday: checkin.checkedInToday,
      checkinStreak: checkin.streak,
      recentGrants: row.recent,
      quests,
      progress: {
        completed: quests.filter((q) => {
          return q.completedCount > 0;
        }).length,
        total: quests.length,
      },
    };
  },
);
