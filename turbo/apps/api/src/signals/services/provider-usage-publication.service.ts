import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { writeDb$ } from "../external/db";

interface UsageEventInput {
  readonly idempotencyKey: string;
  readonly kind: string;
  readonly provider: string;
  readonly category: string;
  readonly quantity: number;
}

interface ProviderUsageBatch {
  readonly orgId: string;
  readonly userId: string;
  readonly runId?: string;
  readonly threadId?: string | null;
  readonly events: readonly UsageEventInput[];
}

interface RunnerUsageBatch {
  readonly orgId: string;
  readonly userId: string;
  readonly runId: string;
  readonly threadId: string | null;
  readonly modelBillable: boolean;
  readonly modelUsageProvider: string | null;
  readonly events: readonly UsageEventInput[];
}

function sortUsageEventsByKey(events: readonly UsageEventInput[]) {
  return [...events].sort((left, right) => {
    return left.idempotencyKey
      .toLowerCase()
      .localeCompare(right.idempotencyKey.toLowerCase());
  });
}

function billableRunnerEventsFromJwt(
  events: readonly UsageEventInput[],
  billing: {
    readonly modelBillable: boolean;
    readonly modelUsageProvider: string | null;
  },
) {
  return sortUsageEventsByKey(
    events
      .filter((event) => {
        return (
          event.quantity > 0 &&
          (event.kind !== "model" || billing.modelBillable)
        );
      })
      .map((event) => {
        if (event.kind !== "model" || billing.modelUsageProvider === null) {
          return event;
        }
        return { ...event, provider: billing.modelUsageProvider };
      }),
  );
}

/**
 * Records runner usage directly from sandbox JWT billing claims without
 * touching `agent_runs`.
 */
export const recordRunnerUsageBatch$ = command(
  async ({ set }, args: RunnerUsageBatch, signal: AbortSignal) => {
    const db = set(writeDb$);
    signal.throwIfAborted();
    const events = billableRunnerEventsFromJwt(args.events, {
      modelBillable: args.modelBillable,
      modelUsageProvider: args.modelUsageProvider,
    });

    if (events.length === 0) {
      return;
    }

    await db
      .insert(usageEvent)
      .values(
        events.map((event) => {
          return {
            ...event,
            orgId: args.orgId,
            userId: args.userId,
            runId: args.runId,
            threadId: args.threadId,
          };
        }),
      )
      .onConflictDoNothing({ target: usageEvent.idempotencyKey });
    signal.throwIfAborted();
  },
);

const resolveThreadIdForRunUsage$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = set(writeDb$);
    const [active] = await db
      .select({ chatThreadId: activeAgentRuns.chatThreadId })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.orgId, args.orgId),
          eq(activeAgentRuns.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (active) {
      return active.chatThreadId;
    }
    // Claimed turn input events use `chat_events.id === runId`.
    const [event] = await db
      .select({ chatThreadId: chatEvents.chatThreadId })
      .from(chatEvents)
      .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId))
      .where(
        and(
          eq(chatEvents.id, args.runId),
          eq(chatThreads.orgId, args.orgId),
          eq(chatThreads.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return event?.chatThreadId ?? null;
  },
);

/** Records provider usage directly into `usage_event`. */
export const recordProviderUsageBatch$ = command(
  async (
    { set },
    args: ProviderUsageBatch,
    signal: AbortSignal,
  ): Promise<void> => {
    if (args.events.length === 0) {
      return;
    }
    const db = set(writeDb$);
    signal.throwIfAborted();
    const threadId =
      args.threadId !== undefined
        ? args.threadId
        : args.runId !== undefined
          ? await set(
              resolveThreadIdForRunUsage$,
              { orgId: args.orgId, userId: args.userId, runId: args.runId },
              signal,
            )
          : null;
    await db
      .insert(usageEvent)
      .values(
        args.events.map((event) => {
          return {
            ...event,
            orgId: args.orgId,
            userId: args.userId,
            runId: args.runId ?? null,
            threadId,
          };
        }),
      )
      .onConflictDoNothing({ target: usageEvent.idempotencyKey });
    signal.throwIfAborted();
  },
);
