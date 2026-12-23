import type { ChatEventUsagePayload } from "@okouai/api-contracts/contracts/chat-threads";
import { CHAT_THREAD_USAGE_RUN_LIMIT } from "@okouai/api-contracts/validators/chat-threads";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import { command } from "ccstate";
import {
  and,
  eq,
  inArray,
  isNotNull,
  max,
  notExists,
  sql,
  sum,
} from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";

import {
  pgInt8ToSafeIntegerDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { canonicalChatInputModelSelection } from "./canonical-chat-event-read.service";
import { writeDb$ } from "../external/db";
import {
  modelCatalog$,
  usageModelDisplayNameResolver,
  type ModelCatalog,
} from "./model-catalog.service";

interface ThreadTurnUsageScope {
  readonly chatEventIds: readonly string[];
  readonly threadId: string;
  readonly orgId: string;
  readonly userId: string;
}

const pendingUsage = alias(usageEvent, "pending_usage");

/**
 * SQL only. Validates each turn trigger `chat_event` by primary key against the
 * thread and reads only settled rows from the 4-day hot `usage_event` ledger.
 * Turns that are still active, have pending usage, were compacted into hourly
 * rollups (>4 days), or were archived out of `chat_events` (>30 days) return no
 * per-turn breakdown.
 */
function settledTurnUsageQuery(args: ThreadTurnUsageScope) {
  const query = new QueryBuilder();
  const provider = sql`COALESCE(NULLIF(${usageEvent.provider}, ''), 'unknown')`;
  return query
    .select({
      runId: sql`${usageEvent.runId}::text`.mapWith(pgTextDecoder).as("run_id"),
      kind: usageEvent.kind,
      provider: provider.mapWith(pgTextDecoder).as("provider"),
      credits: sql`COALESCE(${sum(usageEvent.creditsCharged)}, 0)::bigint`
        .mapWith(pgInt8ToSafeIntegerDecoder)
        .as("credits"),
      settledAt: max(usageEvent.processedAt)
        .mapWith(usageEvent.createdAt)
        .as("settled_at"),
    })
    .from(usageEvent)
    .innerJoin(
      chatEvents,
      and(
        eq(chatEvents.id, usageEvent.runId),
        eq(chatEvents.chatThreadId, args.threadId),
      ),
    )
    .where(
      and(
        eq(usageEvent.orgId, args.orgId),
        eq(usageEvent.userId, args.userId),
        eq(usageEvent.status, "processed"),
        isNotNull(usageEvent.processedAt),
        inArray(usageEvent.runId, [...args.chatEventIds]),
        eq(usageEvent.threadId, args.threadId),
        notExists(
          query
            .select({ runId: activeAgentRuns.runId })
            .from(activeAgentRuns)
            .where(eq(activeAgentRuns.runId, usageEvent.runId)),
        ),
        notExists(
          query
            .select({ id: pendingUsage.id })
            .from(pendingUsage)
            .where(
              and(
                eq(pendingUsage.orgId, usageEvent.orgId),
                eq(pendingUsage.userId, usageEvent.userId),
                eq(pendingUsage.status, "pending"),
                eq(pendingUsage.runId, usageEvent.runId),
              ),
            ),
        ),
      ),
    )
    .groupBy(usageEvent.runId, usageEvent.kind, provider)
    .orderBy(usageEvent.runId, usageEvent.kind, provider)
    .as("settled_turn_usage");
}

interface TurnUsageRow {
  readonly runId: string;
  readonly kind: string;
  readonly provider: string;
  readonly credits: number;
  readonly settledAt: Date;
}

function isModelUsageKind(kind: string): boolean {
  return kind === "model" || kind.startsWith("model/");
}

function groupTurnUsage(rows: readonly TurnUsageRow[], catalog?: ModelCatalog) {
  const grouped = new Map<
    string,
    {
      runId: string;
      settledAtMs: number;
      usage: ChatEventUsagePayload;
    }
  >();
  const displayNameOf = catalog && usageModelDisplayNameResolver(catalog);
  for (const row of rows) {
    const rowSettledAtMs = row.settledAt.getTime();
    const existing = grouped.get(row.runId);
    const settledAtMs = existing
      ? Math.max(existing.settledAtMs, rowSettledAtMs)
      : rowSettledAtMs;
    const run = existing ?? {
      runId: row.runId,
      settledAtMs,
      usage: {
        version: 1 as const,
        totalCredits: 0,
        settledAt: row.settledAt.toISOString(),
        breakdown: [],
      },
    };
    const credits = Math.max(0, row.credits);
    const displayName =
      displayNameOf && isModelUsageKind(row.kind)
        ? displayNameOf(row.provider)
        : undefined;
    const providerEntry = {
      provider: row.provider,
      ...(displayName !== undefined ? { displayName } : {}),
      credits,
    };
    const kind = run.usage.breakdown.find((item) => {
      return item.kind === row.kind;
    });
    const breakdown = kind
      ? run.usage.breakdown.map((item) => {
          return item === kind
            ? {
                ...item,
                credits: item.credits + credits,
                providers: [...item.providers, providerEntry],
              }
            : item;
        })
      : [
          ...run.usage.breakdown,
          {
            kind: row.kind,
            credits,
            providers: [providerEntry],
          },
        ];
    grouped.set(row.runId, {
      runId: row.runId,
      settledAtMs,
      usage: {
        ...run.usage,
        settledAt: new Date(settledAtMs).toISOString(),
        totalCredits: run.usage.totalCredits + credits,
        breakdown,
      },
    });
  }
  return [...grouped.values()].map(({ runId, usage }) => {
    return { runId, usage };
  });
}

export const readChatThreadUsage$ = command(
  async (
    { get, set },
    args: {
      readonly threadId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly chatEventIds: readonly string[];
      readonly includeReasoningEffort: boolean;
    },
    signal: AbortSignal,
  ) => {
    const uniqueIds = [...new Set(args.chatEventIds)];
    if (
      uniqueIds.length === 0 ||
      uniqueIds.length > CHAT_THREAD_USAGE_RUN_LIMIT
    ) {
      throw new Error("Invalid chat usage batch size");
    }
    const db = set(writeDb$);
    const settled = settledTurnUsageQuery({ ...args, chatEventIds: uniqueIds });
    const joined = await db
      .select({
        turn: {
          runId: settled.runId,
          kind: settled.kind,
          provider: settled.provider,
          credits: settled.credits,
          settledAt: settled.settledAt,
        },
      })
      .from(chatThreads)
      .leftJoin(settled, sql`true`)
      .where(
        and(
          eq(chatThreads.id, args.threadId),
          eq(chatThreads.orgId, args.orgId),
          eq(chatThreads.userId, args.userId),
        ),
      );
    signal.throwIfAborted();
    if (joined.length === 0) {
      return null;
    }
    const rows: TurnUsageRow[] = joined.flatMap((row) => {
      return row.turn ? [row.turn] : [];
    });
    const catalog = rows.some((row) => {
      return isModelUsageKind(row.kind);
    })
      ? await get(modelCatalog$)
      : undefined;
    signal.throwIfAborted();
    const runs = groupTurnUsage(rows, catalog);
    if (!args.includeReasoningEffort) {
      return { runs };
    }

    // Claimed inputs survive usage rollup and can have no billable usage at all.
    const inputs = await db
      .select({
        runId: chatEvents.id,
        selection: canonicalChatInputModelSelection(),
      })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, args.threadId),
          eq(chatEvents.id, chatEvents.runId),
          inArray(chatEvents.id, uniqueIds),
        ),
      );
    signal.throwIfAborted();
    const reasoningEfforts = Object.fromEntries(
      inputs.flatMap(({ runId, selection }) => {
        return selection?.reasoningEffort
          ? [[runId, selection.reasoningEffort] as const]
          : [];
      }),
    );
    return { runs, reasoningEfforts };
  },
);
