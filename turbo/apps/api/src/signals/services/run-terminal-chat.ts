import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { publicProviderBalanceFailureReason } from "@okouai/api-contracts/contracts/run-balance-errors";
import {
  normalizeRunFailureReason,
  type RunFailureReasonToken,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  nullableDriverValueDecoder,
  pgInt8ToSafeIntegerDecoder,
} from "../../lib/db-structured-result";
import { integrationCompletionFallbackEventIdForRun } from "./assistant-event-id";
import {
  canonicalChatEventInputQueries,
  canonicalChatEventInsertSql,
} from "./chat-event-append.service";
import { prepareChatEvent } from "./chat-event.service";
import {
  canonicalDeliveryEventReadPlan,
  type ChatRunInfo,
  type TerminalChatRunInputContextType,
} from "./chat-run-state-read.service";

const EXTERNAL_DELIVERY_CONTEXT_TYPES: Readonly<Partial<Record<string, true>>> =
  Object.freeze({
    slack: true,
    feishu: true,
    teams: true,
    discord: true,
    wechat: true,
    telegram: true,
    email: true,
    agentphone: true,
  });

export const COMPLETION_FALLBACK_CONTEXT_TYPES: Readonly<
  Partial<Record<string, true>>
> = Object.freeze({
  teams: true,
  discord: true,
  wechat: true,
  telegram: true,
  email: true,
  agentphone: true,
});

export function isExternalDeliveryContextType(
  contextType: TerminalChatRunInputContextType,
): boolean {
  return (
    contextType !== null &&
    Object.hasOwn(EXTERNAL_DELIVERY_CONTEXT_TYPES, contextType)
  );
}

export function publicChatFailureReason(
  run: Pick<ChatRunInfo, "failureReason" | "modelProvider">,
): RunFailureReasonToken {
  if (run.failureReason === "provider_insufficient_credits") {
    return normalizeRunFailureReason(
      publicProviderBalanceFailureReason(run.modelProvider),
    );
  }
  // Clients use invalid_credentials to offer personal subscription recovery.
  if (
    run.failureReason === "invalid_credentials" &&
    isBuiltInModelProviderType(run.modelProvider)
  ) {
    return "unknown";
  }
  return normalizeRunFailureReason(run.failureReason);
}

export interface ChatFailure {
  readonly reason: RunFailureReasonToken;
  readonly message: string;
}

/** The same locked winner that releases the slot reserves the chat sequence.
 * A deleted thread or a losing transition contributes no input. Integration
 * fallback output, when required, must precede the terminal marker. */
export function terminalChatEventPlan(args: {
  readonly terminalRuns: SQL;
  readonly chatThreadId: string | null;
  readonly runId: string;
  readonly at: Date;
  readonly contextType: TerminalChatRunInputContextType;
  readonly failure?: ChatFailure;
}) {
  const { chatThreadId, runId, at, failure, contextType } = args;
  const decoder = nullableDriverValueDecoder(pgInt8ToSafeIntegerDecoder);
  if (chatThreadId === null) {
    return {
      ctes: [],
      marker: null,
      seqId: sql`NULL::bigint`.mapWith(decoder),
    };
  }
  const identity = { chatThreadId, runId, createdAt: at };
  const marker = prepareChatEvent(
    failure
      ? {
          ...identity,
          eventType: "run.failed",
          content: failure.message,
          failureReason: failure.reason,
        }
      : { ...identity, eventType: "run.completed" },
  ).row;
  const fallback =
    !failure &&
    contextType !== null &&
    Object.hasOwn(COMPLETION_FALLBACK_CONTEXT_TYPES, contextType)
      ? prepareChatEvent({
          ...identity,
          id: integrationCompletionFallbackEventIdForRun(runId),
          eventType: "output.message",
          content: "Task completed successfully.",
        }).row
      : null;
  const eligible = sql`EXISTS (SELECT 1 FROM ${args.terminalRuns} AS r
    JOIN ${chatThreads} AS t ON t.id = r.chat_thread_id
      AND t.org_id = r.org_id AND t.user_id = r.user_id
    WHERE r.trigger_source IS NOT NULL AND t.id = ${chatThreadId}::uuid)`;
  const queries = canonicalChatEventInputQueries(
    fallback ? [fallback, marker] : [marker],
    fallback
      ? sql`${eligible} AND (event.ordinal = 1 OR NOT EXISTS (
      SELECT 1 FROM ${chatEvents} WHERE ${canonicalDeliveryEventReadPlan(runId).condition}
        OR ${chatEvents.id} = ${fallback.id}::uuid))`
      : eligible,
  );
  const qb = new QueryBuilder();
  return {
    ctes: [
      qb.$with("input", {}).as(queries.input),
      qb.$with("counts", {}).as(queries.counts),
      qb.$with("reserved", {}).as(queries.reserved),
      qb
        .$with("terminal_chat_events", {})
        .as(canonicalChatEventInsertSql("run-lifecycle")),
    ],
    marker: { id: marker.id, createdAt: at, message: failure?.message },
    seqId:
      sql`(SELECT seq_id FROM terminal_chat_events WHERE id = ${marker.id}::uuid)`.mapWith(
        decoder,
      ),
  };
}
