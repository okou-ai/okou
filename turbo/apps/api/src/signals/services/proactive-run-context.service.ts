import { reflectionEnabled } from "./proactive-reflection";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
  pgBooleanDecoder,
} from "../../lib/db-structured-result";
import {
  activePlatformScheduleOwnerQuery,
  activityWindowStart,
} from "./platform-schedule-activity.service";
import { nowDate } from "../../lib/time";
import {
  proactiveTasks,
  type ProactiveTask,
} from "@okouai/api-contracts/contracts/proactive";
import { userLocaleSchema } from "@okouai/api-contracts/contracts/user-preferences";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { proactiveOccurrences } from "@okouai/db/schema/proactive-schedule";
import { command, computed, type Computed } from "ccstate";
import { and, desc, eq, gte, lt, sql } from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import { boolean, date, object, string, enum as zEnum } from "zod";
import { db$ } from "../external/db";
import type { AgentRunContextSignals } from "./agent-run-context.signals";
import {
  MORNING_BRIEF_INSTRUCTION,
  PROACTIVE_SUGGESTIONS_INSTRUCTION,
} from "./proactive-task-instructions";
import { PROACTIVE_LEARNING_INSTRUCTION } from "./proactive-nightly-instructions";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";

export const PROACTIVE_SELECTED_MODEL = "okou/proactive";
export const proactiveInstructions = Object.freeze({
  "morning-brief": MORNING_BRIEF_INSTRUCTION,
  suggestions: PROACTIVE_SUGGESTIONS_INSTRUCTION,
  learning: PROACTIVE_LEARNING_INSTRUCTION,
} satisfies Record<Exclude<ProactiveTask, "reflection">, string>);
const inputSchema = object({
  scheduledAt: date(),
  previousCheckAt: date().nullable(),
  task: zEnum(proactiveTasks).exclude(["reflection"]),
  suggestionsEnabled: boolean(),
  cardDeliveryEnabled: boolean(),
  includeReflection: boolean(),
  locale: userLocaleSchema.nullable(),
  previousReflection: string().nullable(),
});
interface ProactiveIdentity {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
  readonly id: string;
}

/** Prepare and commit use the same ownership predicate. The committing read locks the observed schedule. */
export function proactiveInputSql(
  identity: ProactiveIdentity,
  commit?: {
    readonly suggestionsEnabled: boolean;
    readonly cardDeliveryEnabled: boolean;
    readonly includeReflection: boolean;
  },
) {
  const suggestions = sql`coalesce(m.proactive_suggestions_enabled,false)`;
  return sql`SELECT o.task,o.scheduled_at,o.preference_revision,${suggestions} AS "suggestionsEnabled",coalesce(f.suggestions,true) AS "cardDeliveryEnabled",
    gate.enabled AS "includeReflection",m.locale,r.content AS "previousReflection"
    FROM proactive_occurrences o JOIN proactive_schedules s USING (org_id,user_id,task)
    JOIN chat_threads t ON t.id=o.chat_thread_id AND t.org_id=o.org_id AND t.user_id=o.user_id AND t.hidden
    JOIN org_members_cache member ON member.org_id=o.org_id AND member.user_id=o.user_id
    LEFT JOIN org_members_metadata m ON m.org_id=o.org_id AND m.user_id=o.user_id
    LEFT JOIN feed_preferences f ON f.org_id=o.org_id AND f.user_id=o.user_id
    CROSS JOIN LATERAL (
      SELECT o.task='learning' AND ${reflectionEnabled(sql`o.org_id`, sql`o.user_id`)} AS enabled
    ) gate
    LEFT JOIN member_reflections r ON gate.enabled AND r.org_id=o.org_id AND r.user_id=o.user_id
    WHERE o.id=${identity.id}::uuid AND o.org_id=${identity.orgId} AND o.user_id=${identity.userId}
      AND o.chat_thread_id=${identity.chatThreadId}::uuid AND s.chat_thread_id=o.chat_thread_id
      AND o.settled_at IS NULL AND o.run_id IS NULL AND o.preference_revision=s.preference_revision
      AND s.enabled AND s.intended_enabled AND o.task<>'reflection'
      AND (o.task='morning-brief' OR ${suggestions})
      AND EXISTS (${activePlatformScheduleOwnerQuery(identity, nowDate())})
      ${commit ? sql`AND gate.enabled=${commit.includeReflection} AND ${suggestions}=${commit.suggestionsEnabled} AND coalesce(f.suggestions,true)=${commit.cardDeliveryEnabled} FOR UPDATE OF s,o` : sql.empty()}`;
}

// Use the previous successful check's input timestamp, not its completion time.
// Work arriving while that check ran still belongs to the next discovery window.
function previousSuggestionsCheck(identity: ProactiveIdentity, cutoff: Date) {
  const occurrence = proactiveOccurrences;
  const queued = alias(chatEvents, "queued_input");
  return new QueryBuilder()
    .select({ createdAt: queued.createdAt })
    .from(occurrence)
    .innerJoin(queued, eq(queued.id, occurrence.id))
    .innerJoin(
      chatEvents,
      and(
        eq(chatEvents.runId, occurrence.runId),
        chatEventTerminalPredicate(chatEvents.eventType),
        eq(chatEvents.eventType, "run.completed"),
      ),
    )
    .where(
      and(
        sql`source.task = 'suggestions'`,
        eq(occurrence.orgId, identity.orgId),
        eq(occurrence.userId, identity.userId),
        eq(occurrence.chatThreadId, identity.chatThreadId),
        eq(occurrence.task, "suggestions"),
        eq(occurrence.preferenceRevision, sql`source.preference_revision`),
        gte(occurrence.scheduledAt, activityWindowStart(cutoff)),
        lt(occurrence.scheduledAt, sql`source.scheduled_at`),
      ),
    )
    .orderBy(desc(occurrence.scheduledAt))
    .limit(1);
}

function suggestionsDiscoveryWindow(previous: Date | null, cutoff: Date) {
  const start = previous
    ? new Date(previous.getTime() - 15 * 60_000)
    : new Date(cutoff.getTime() - 24 * 60 * 60_000);
  return `Discovery window (UTC): from ${start.toISOString()} inclusive to ${cutoff.toISOString()} exclusive.`;
}

export function createProactiveInput(
  bootstrap: AgentRunContextSignals,
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
) {
  return computed(async (get) => {
    const event = await get(pickedEvent$);
    if (
      event?.contextType !== "proactive" ||
      event.eventType !== "input.prompt" ||
      event.contextId !== event.id
    ) {
      return null;
    }
    const identity = { ...bootstrap, id: event.id };
    const activityCadence = isFeatureEnabled(
      FeatureSwitchKey.ProactiveActivityCadence,
      await get(bootstrap.featureSwitches$),
    );
    const previous = activityCadence
      ? sql`(${previousSuggestionsCheck(identity, event.createdAt)})`
      : sql`NULL`;
    const [input] = await get(db$)
      .select({
        previousCheckAt: previous.mapWith(
          nullableDriverValueDecoder(chatEvents.createdAt),
        ),
        scheduledAt: sql`source.scheduled_at`.mapWith(
          proactiveOccurrences.scheduledAt,
        ),
        task: sql`source.task`.mapWith(pgTextDecoder),
        suggestionsEnabled: sql`source."suggestionsEnabled"`.mapWith(
          pgBooleanDecoder,
        ),
        cardDeliveryEnabled: sql`source."cardDeliveryEnabled"`.mapWith(
          pgBooleanDecoder,
        ),
        includeReflection: sql`source."includeReflection"`.mapWith(
          pgBooleanDecoder,
        ),
        locale: sql`source.locale`.mapWith(
          nullableDriverValueDecoder(pgTextDecoder),
        ),
        previousReflection: sql`source."previousReflection"`.mapWith(
          nullableDriverValueDecoder(pgTextDecoder),
        ),
      })
      .from(sql`(${proactiveInputSql(identity)}) AS source`);
    if (!input) {
      return null;
    }
    const source = inputSchema.parse(input);
    return {
      ...source,
      discoveryWindow:
        activityCadence && source.task === "suggestions"
          ? suggestionsDiscoveryWindow(source.previousCheckAt, event.createdAt)
          : null,
    };
  });
}

export const proactiveRunReceipt$ = command(
  async (
    { get },
    owner: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
    },
    signal: AbortSignal,
  ) => {
    const [row] = await get(db$)
      .select({
        id: proactiveOccurrences.id,
        task: proactiveOccurrences.task,
        suggestionsEnabled: proactiveOccurrences.suggestionsEnabled,
        cardDeliveryEnabled: proactiveOccurrences.cardDeliveryEnabled,
      })
      .from(proactiveOccurrences)
      .where(
        and(
          eq(proactiveOccurrences.runId, owner.runId),
          eq(proactiveOccurrences.orgId, owner.orgId),
          eq(proactiveOccurrences.userId, owner.userId),
        ),
      );
    signal.throwIfAborted();
    return row ?? null;
  },
);
