import type { ChatEventType } from "@okouai/api-contracts/contracts/chat-events";
import {
  chatEventRunlessInputPredicate,
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import {
  and,
  eq,
  exists,
  gt,
  inArray,
  isNull,
  notExists,
  sql,
  type SQL,
} from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import type { ChildAutonomyBudget } from "./autonomy-budget.service";

export type QueuedUserMessageContextType = NonNullable<
  (typeof chatEvents.$inferSelect)["contextType"]
>;
export type QueuedUserMessageTriggerSource =
  | "proactive"
  | "web"
  | "agent"
  | "slack"
  | "discord"
  | "wechat"
  | "feishu"
  | "lark"
  | "teams"
  | "telegram"
  | "email"
  | "agentphone";

export function isWebChatContextType(
  contextType: QueuedUserMessageContextType,
): contextType is Extract<QueuedUserMessageContextType, "web" | "agent_run"> {
  return contextType === "web" || contextType === "agent_run";
}

export interface QueuedUserMessage {
  readonly id: string;
  readonly contextType: Exclude<QueuedUserMessageContextType, "automation">;
  readonly autonomyBudget:
    | ChildAutonomyBudget
    | { readonly kind: "unavailable"; readonly message: string };
}

const queuedChatEvent = alias(chatEvents, "queued_chat_event");
const queuedChatEventRevoker = alias(chatEvents, "queued_chat_event_revoker");
const pendingWatermarkTerminal = alias(
  chatEvents,
  "pending_watermark_terminal",
);
const pendingWatermarkClaimed = alias(chatEvents, "pending_watermark_claimed");
const pendingWatermarkOrig = alias(chatEvents, "pending_watermark_orig");

/**
 * Lower-bound `chat_events.seq_id` using the original queued event claimed by
 * the thread's latest terminal run. Because `pick` claims strictly in FIFO
 * `seq_id` order and every run's launch `input.prompt` uses `id = run_id` with
 * `revokes_event_id` pointing to the original queued row, no unrevoked
 * `input.prompt` or `input.automation` can exist at or before `orig.seq_id`.
 * Falls back to `0` when no terminal run or retained origin row exists.
 */
export function pendingThreadInputWatermarkCondition(threadId: string): SQL {
  const lastTerminal = new QueryBuilder()
    .select({ runId: pendingWatermarkTerminal.runId })
    .from(pendingWatermarkTerminal)
    .where(
      and(
        eq(pendingWatermarkTerminal.chatThreadId, threadId),
        chatEventTerminalPredicate(pendingWatermarkTerminal.eventType),
      ),
    )
    // Match `idx_chat_events_thread_run_terminal_created` DESC NULLS LAST order.
    .orderBy(sql`${pendingWatermarkTerminal.createdAt} DESC NULLS LAST`)
    .limit(1)
    .as("pending_watermark_last_terminal");

  const watermark = new QueryBuilder()
    .select({ seqId: pendingWatermarkOrig.seqId })
    .from(lastTerminal)
    .innerJoin(
      pendingWatermarkClaimed,
      eq(pendingWatermarkClaimed.id, lastTerminal.runId),
    )
    .innerJoin(
      pendingWatermarkOrig,
      eq(pendingWatermarkOrig.id, pendingWatermarkClaimed.revokesEventId),
    );

  return gt(chatEvents.seqId, sql`COALESCE(${watermark}, 0)`);
}

export function queuedThreadInputCondition(threadId: string) {
  return and(
    eq(chatEvents.chatThreadId, threadId),
    chatEventRunlessInputPredicate(chatEvents.runId, chatEvents.eventType),
    inArray(chatEvents.eventType, ["input.prompt", "input.automation"]),
    pendingThreadInputWatermarkCondition(threadId),
    notExists(
      new QueryBuilder()
        .select({ id: queuedChatEventRevoker.id })
        .from(queuedChatEventRevoker)
        .where(eq(queuedChatEventRevoker.revokesEventId, chatEvents.id)),
    ),
  );
}

/** Whether the outer ChatEvent row is an unclaimed, unrevoked prompt. */
export function queuedUserMessageExists(): SQL {
  return exists(
    new QueryBuilder()
      .select({ id: queuedChatEvent.id })
      .from(queuedChatEvent)
      .where(
        and(
          eq(queuedChatEvent.id, chatEvents.id),
          eq(queuedChatEvent.eventType, "input.prompt" satisfies ChatEventType),
          isNull(queuedChatEvent.runId),
          notExists(
            new QueryBuilder()
              .select({ id: queuedChatEventRevoker.id })
              .from(queuedChatEventRevoker)
              .where(
                eq(queuedChatEventRevoker.revokesEventId, queuedChatEvent.id),
              ),
          ),
        ),
      ),
  );
}
