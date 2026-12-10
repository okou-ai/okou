import {
  AUTO_SELECTED_MODEL,
  isAutoRunPreset,
} from "@okouai/core/auto-run-model";
import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { agentRuns } from "@okouai/db/runtime/agent-run";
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

export class RunnerUsageRunMissingError extends Error {}

interface RunnerUsageBatch {
  readonly orgId: string;
  readonly userId: string;
  readonly runId: string;
  readonly threadId?: string | null;
  readonly modelBillable?: boolean;
  readonly modelUsageProvider?: string | null;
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
 * Temporary Release 1 fallback for legacy sandbox JWTs issued within 3 hours
 * before deploy (lacking billing claims). Remove in Release 2.
 */
function legacyBillableRunnerEvents(
  events: readonly UsageEventInput[],
  run: {
    readonly triggerSource: string | null;
    readonly modelProvider: string | null;
    readonly selectedModel: string | null;
    readonly modelRuntimeModel: string | null;
    readonly modelUsageProvider: string | null;
  },
) {
  return sortUsageEventsByKey(
    events
      .filter((event) => {
        return (
          event.quantity > 0 &&
          (event.kind !== "model" ||
            run.triggerSource === null ||
            run.modelProvider === null ||
            isBuiltInModelProviderType(run.modelProvider))
        );
      })
      .map((event) => {
        if (event.kind !== "model") {
          return event;
        }
        if (run.modelUsageProvider !== null) {
          return { ...event, provider: run.modelUsageProvider };
        }
        if (run.selectedModel !== AUTO_SELECTED_MODEL) {
          return event;
        }
        if (!isAutoRunPreset(run.modelRuntimeModel)) {
          throw new Error(
            "Canonical Auto usage requires its captured runtime model",
          );
        }
        return { ...event, provider: run.modelRuntimeModel };
      }),
  );
}

/**
 * Records runner usage directly from sandbox JWT billing claims without
 * touching `agent_runs` or `billing_run_attribution`. Falls back to
 * `agent_runs` only for pre-Release-1 JWTs lacking `modelBillable`.
 */
export const recordRunnerUsageBatch$ = command(
  async ({ set }, args: RunnerUsageBatch, signal: AbortSignal) => {
    const db = set(writeDb$);
    signal.throwIfAborted();
    let threadId: string | null;
    let events: readonly UsageEventInput[];

    if (args.modelBillable !== undefined) {
      threadId = args.threadId ?? null;
      events = billableRunnerEventsFromJwt(args.events, {
        modelBillable: args.modelBillable,
        modelUsageProvider: args.modelUsageProvider ?? null,
      });
    } else {
      // Rollout fallback (existing runner/sandbox): pre-Release-1 sandbox JWTs
      // lack billing claims. Remove in PR 2 after Release 1 serves >= 3h past
      // the 3h sandbox JWT TTL and draining sandboxes exit.
      const [run] = await db
        .select({
          triggerSource: agentRuns.triggerSource,
          threadId: agentRuns.chatThreadId,
          modelProvider: agentRuns.modelProvider,
          selectedModel: agentRuns.selectedModel,
          modelRuntimeModel: agentRuns.modelRuntimeModel,
          modelUsageProvider: agentRuns.modelUsageProvider,
        })
        .from(agentRuns)
        .where(
          and(
            eq(agentRuns.id, args.runId),
            eq(agentRuns.orgId, args.orgId),
            eq(agentRuns.userId, args.userId),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (!run) {
        throw new RunnerUsageRunMissingError("Run not found");
      }
      threadId = run.threadId;
      events = legacyBillableRunnerEvents(args.events, run);
    }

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
            threadId,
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

/** Records provider usage directly into `usage_event` without `billing_run_attribution`. */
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
