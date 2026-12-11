import type { webhookUsageEventContract } from "@okouai/api-contracts/contracts/webhooks";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { xResourceReads } from "@okouai/db/schema/x-resource-usage";
import { and, eq, inArray, notExists, sql } from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import type { output } from "zod";
import { nullableDriverValueDecoder } from "../../lib/db-structured-result";

export type UsageBody = output<typeof webhookUsageEventContract.send.body>;
type UsageObservation = UsageBody["events"][number];
type Owner = {
  readonly orgId: string;
  readonly userId: string;
  readonly runId: string;
};
const CLOCK_TOLERANCE_MS = 5 * 60 * 1000;
const DAY_MS = 24 * 60 * 60 * 1000;

export class XResourceUsageError extends Error {
  constructor(
    readonly status: 400 | 404 | 409,
    message: string,
  ) {
    super(message);
  }
}

export function orderedUsageSources(events: readonly UsageObservation[]) {
  const ordered = events
    .map((event) => {
      return { ...event, idempotencyKey: event.idempotencyKey.toLowerCase() };
    })
    .sort((left, right) => {
      return left.idempotencyKey.localeCompare(right.idempotencyKey);
    });
  if (
    new Set(
      ordered.map((event) => {
        return event.idempotencyKey;
      }),
    ).size !== ordered.length
  ) {
    throw new XResourceUsageError(
      400,
      "Usage source UUIDs must be distinct within a batch",
    );
  }
  return ordered;
}

export function checkObservationTimes(
  clock: Date | undefined,
  events: readonly UsageObservation[],
  run: { readonly createdAt: Date; readonly completedAt: Date | null },
): void {
  if (!clock) {
    throw new Error("X resource database clock returned no row");
  }
  const today = clock.toISOString().slice(0, 10);
  const yesterday = new Date(clock.getTime() - DAY_MS)
    .toISOString()
    .slice(0, 10);
  for (const event of events) {
    if (!("protocol" in event)) {
      continue;
    }
    const day = event.observedAt.slice(0, 10);
    const observedAt = Date.parse(event.observedAt);
    if (
      (day !== today && day !== yesterday) ||
      observedAt > clock.getTime() + CLOCK_TOLERANCE_MS ||
      observedAt < run.createdAt.getTime() - CLOCK_TOLERANCE_MS ||
      (run.completedAt !== null &&
        observedAt > run.completedAt.getTime() + CLOCK_TOLERANCE_MS)
    ) {
      throw new XResourceUsageError(
        400,
        "X resource observation time is outside the admitted window",
      );
    }
  }
}

const terminalEvent = alias(chatEvents, "x_usage_run_terminal");

function terminalEventJoin(runId: string) {
  return and(
    eq(terminalEvent.runId, runId),
    chatEventTerminalPredicate(terminalEvent.eventType),
  );
}

function activeRunOwner(owner: Owner) {
  return and(
    eq(activeAgentRuns.runId, owner.runId),
    eq(activeAgentRuns.orgId, owner.orgId),
    eq(activeAgentRuns.userId, owner.userId),
  );
}

/**
 * The admitted window of a Run, as at most one row. While the Run holds its
 * active row, that row starts the window; its terminal chat event bounds it
 * even while a cancelled or timed-out Run keeps the row until its Runner
 * reports completion. Once the row is gone, the claimed turn input (written
 * with `chat_events.id === runId` in the Run's launch statement) starts it.
 * Completion publishes the terminal event no earlier than the Run's terminal
 * transition, so usage reported shortly after completion is still admitted.
 * No terminal event yet leaves the window open.
 */
export function xUsageRunQuery(owner: Owner) {
  const qb = new QueryBuilder();
  const active = qb
    .select({
      createdAt: sql`${activeAgentRuns.createdAt}`
        .mapWith(activeAgentRuns.createdAt)
        .as("run_created_at"),
      completedAt: sql`${terminalEvent.createdAt}`
        .mapWith(nullableDriverValueDecoder(terminalEvent.createdAt))
        .as("run_completed_at"),
      threadId: sql`${activeAgentRuns.chatThreadId}`
        .mapWith(nullableDriverValueDecoder(activeAgentRuns.chatThreadId))
        .as("run_thread_id"),
    })
    .from(activeAgentRuns)
    .leftJoin(terminalEvent, terminalEventJoin(owner.runId))
    .where(activeRunOwner(owner));
  const claimed = qb
    .select({
      createdAt: sql`${chatEvents.createdAt}`
        .mapWith(chatEvents.createdAt)
        .as("run_created_at"),
      completedAt: sql`${terminalEvent.createdAt}`
        .mapWith(nullableDriverValueDecoder(terminalEvent.createdAt))
        .as("run_completed_at"),
      threadId: sql`${chatEvents.chatThreadId}`
        .mapWith(nullableDriverValueDecoder(chatEvents.chatThreadId))
        .as("run_thread_id"),
    })
    .from(chatEvents)
    .leftJoin(terminalEvent, terminalEventJoin(owner.runId))
    .where(
      and(
        eq(chatEvents.id, owner.runId),
        eq(chatEvents.runId, owner.runId),
        eq(chatEvents.orgId, owner.orgId),
        eq(chatEvents.userId, owner.userId),
        notExists(
          qb
            .select({ runId: activeAgentRuns.runId })
            .from(activeAgentRuns)
            .where(activeRunOwner(owner)),
        ),
      ),
    );
  return active.unionAll(claimed).as("x_usage_run");
}

/** Model usage follows the Run's signed launch-time BYOK decision. */
export function billableXUsage(
  events: readonly UsageObservation[],
  modelBillable: boolean,
) {
  return events.filter((event) => {
    return event.quantity > 0 && (event.kind !== "model" || modelBillable);
  });
}

function sourceColumns() {
  return {
    source: usageEvent.idempotencyKey,
    runId: usageEvent.runId,
    orgId: usageEvent.orgId,
    userId: usageEvent.userId,
    kind: usageEvent.kind,
    provider: usageEvent.provider,
    category: usageEvent.category,
  };
}
type PriorSource = Pick<
  typeof usageEvent.$inferSelect,
  "runId" | "orgId" | "userId" | "kind" | "provider" | "category"
> & { readonly source: string };
export function usageSourceRetryQuery(sources: readonly string[]) {
  return new QueryBuilder()
    .select(sourceColumns())
    .from(usageEvent)
    .where(inArray(usageEvent.idempotencyKey, sources))
    .as("usage_source_retries");
}
export function checkUsageSourceRetries(
  prior: readonly PriorSource[],
  events: readonly UsageObservation[],
  owner: Owner,
): void {
  const bySource = new Map(
    prior.map((row) => {
      return [row.source, row];
    }),
  );
  for (const event of events) {
    const row = bySource.get(event.idempotencyKey);
    if (
      !row ||
      row.runId !== owner.runId ||
      row.orgId !== owner.orgId ||
      row.userId !== owner.userId ||
      row.kind !== event.kind ||
      row.provider !== event.provider ||
      row.category !== event.category
    ) {
      throw new XResourceUsageError(
        409,
        "Usage source identity conflicts with this request",
      );
    }
  }
}

function resourceKey(value: typeof xResourceReads.$inferInsert): string {
  return `${value.utcDay}:${value.resourceType}:${value.resourceId}`;
}
export function xUsageResourceClaims(
  events: readonly UsageObservation[],
  owned: ReadonlySet<string>,
) {
  const quantities = new Map<string, number>();
  const claims = new Map<
    string,
    { read: typeof xResourceReads.$inferInsert; source: string }
  >();
  for (const event of events) {
    if (!owned.has(event.idempotencyKey)) {
      continue;
    }
    if (!("protocol" in event)) {
      quantities.set(event.idempotencyKey, event.quantity);
      continue;
    }
    quantities.set(
      event.idempotencyKey,
      event.remainder.reduce((sum, item) => {
        return sum + item.quantity;
      }, 0),
    );
    for (const resource of event.resources) {
      const read = {
        utcDay: event.observedAt.slice(0, 10),
        resourceType: event.category === "posts.read" ? "post" : "user",
        resourceId: resource.id,
      };
      const key = resourceKey(read);
      if (!claims.has(key)) {
        claims.set(key, { read, source: event.idempotencyKey });
      }
    }
  }
  const ordered = [...claims.entries()]
    .sort(([left], [right]) => {
      return left.localeCompare(right);
    })
    .map(([, claim]) => {
      return claim.read;
    });
  return { quantities, claims, ordered };
}
export function resourceUsagePublicationSql(
  prepared: ReturnType<typeof xUsageResourceClaims>,
  reads: readonly (typeof xResourceReads.$inferSelect)[],
) {
  const quantities = new Map(prepared.quantities);
  for (const read of reads) {
    const claim = prepared.claims.get(resourceKey(read));
    if (!claim) {
      throw new Error("Inserted resource has no source owner");
    }
    const quantity = quantities.get(claim.source);
    if (quantity === undefined) {
      throw new Error("Resource owner has no quantity");
    }
    quantities.set(claim.source, quantity + 1);
  }
  const positive = [...quantities].filter(([, quantity]) => {
    return quantity > 0;
  });
  const zero = [...quantities]
    .filter(([, quantity]) => {
      return quantity === 0;
    })
    .map(([source]) => {
      return source;
    });
  const remove = sql`DELETE FROM ${usageEvent} WHERE ${usageEvent.idempotencyKey} = ANY(${sql.param(zero)}::uuid[])`;
  if (positive.length === 0) {
    return remove;
  }
  const values = positive.map(([source, amount]) => {
    return sql`(${source}::uuid, ${amount}::bigint)`;
  });
  return sql`WITH removed AS (${remove}) UPDATE ${usageEvent} SET quantity = observed.amount
    FROM (VALUES ${sql.join(values, sql`, `)}) AS observed(source, amount)
    WHERE ${usageEvent.idempotencyKey} = observed.source`;
}
