import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command } from "ccstate";
import { and, eq, isNotNull } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";

import { now } from "../../lib/time";
import { db$ } from "../external/db";
import { recordSandboxOperation } from "../external/sandbox-op-log";
import { settle } from "../utils";
import {
  canonicalChatEventContent,
  canonicalChatEventDeliveryContent,
  canonicalChatEventError,
  canonicalChatEventRunFailureId,
} from "./canonical-chat-event-read.service";
import { chatEventTypeIn } from "./chat-event-type.service";

const runEvents = alias(chatEvents, "run_events");

export type ChannelChatDeliveryOutcome =
  "delivered" | "failed" | "skipped_revoked";

export function replyToFooter(mention: string | undefined): string | undefined {
  return mention ? `Reply to ${mention}` : undefined;
}

export function admissionFailureEventCondition(args: {
  readonly chatEventId: string;
  readonly chatThreadId: string;
}) {
  return and(
    eq(chatEvents.id, args.chatEventId),
    eq(chatEvents.chatThreadId, args.chatThreadId),
    chatEventTypeIn(["output.error"]),
    isNotNull(canonicalChatEventContent()),
  );
}

/** Load the channel run owner and delivery event in one joined read. */
export const loadChannelChatDeliveryRunAndEvent$ = command(
  async (
    { get },
    args: {
      readonly channelLabel: string;
      readonly contextType:
        "slack" | "teams" | "feishu" | "telegram" | "agentphone";
      readonly runId: string;
      readonly chatEventId: string;
    },
    signal: AbortSignal,
  ) => {
    const [row] = await get(db$)
      .select({
        orgId: runEvents.orgId,
        userId: runEvents.userId,
        chatThreadId: runEvents.chatThreadId,
        content: canonicalChatEventDeliveryContent(),
        error: canonicalChatEventError(),
        runFailureId: canonicalChatEventRunFailureId(),
        failureReason: chatEvents.failureReason,
      })
      .from(runEvents)
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, runEvents.chatThreadId),
          eq(chatThreads.orgId, runEvents.orgId),
          eq(chatThreads.userId, runEvents.userId),
        ),
      )
      .leftJoin(
        chatEvents,
        and(
          eq(chatEvents.id, args.chatEventId),
          eq(chatEvents.runId, runEvents.id),
          eq(chatEvents.chatThreadId, runEvents.chatThreadId),
          chatEventTypeIn([
            "output.message",
            "output.error",
            "run.failed",
            "run.cancelled",
          ]),
          isNotNull(canonicalChatEventDeliveryContent()),
        ),
      )
      .where(
        and(
          eq(runEvents.id, args.runId),
          eq(runEvents.contextType, args.contextType),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row?.chatThreadId) {
      throw new Error(
        `${args.channelLabel} chat delivery run context is unavailable`,
      );
    }
    if (!row.content) {
      throw new Error(
        `${args.channelLabel} chat delivery message is unavailable`,
      );
    }
    return {
      run: {
        orgId: row.orgId,
        userId: row.userId,
        chatThreadId: row.chatThreadId,
      },
      messageContent: row.content,
      messageError: row.error,
      runFailureId: row.runFailureId,
      failureReason: row.failureReason,
    };
  },
);

export function recordChannelChatDelivery(args: {
  readonly actionType:
    | "slack_chat_delivery"
    | "teams_chat_delivery"
    | "feishu_chat_delivery"
    | "telegram_chat_delivery"
    | "agentphone_chat_delivery";
  readonly runId: string;
  readonly startedAt: number;
  readonly success: boolean;
  readonly outcome: ChannelChatDeliveryOutcome;
}): void {
  recordSandboxOperation({
    sandboxType: "chat",
    actionType: args.actionType,
    durationMs: Math.max(0, now() - args.startedAt),
    success: args.success,
    runId: args.runId,
    dimensions: { outcome: args.outcome },
  });
}

export async function runChannelChatDeliveryDispatch(
  args: {
    readonly actionType:
      | "slack_chat_delivery"
      | "teams_chat_delivery"
      | "feishu_chat_delivery"
      | "agentphone_chat_delivery";
    readonly channelName: string;
    readonly runId: string;
    readonly chatEventId: string;
    readonly log: {
      readonly warn: (msg: string, meta?: Record<string, unknown>) => void;
      readonly debug: (msg: string, meta?: Record<string, unknown>) => void;
    };
    readonly logSkippedRevoked?: boolean;
  },
  deliver: Promise<"delivered" | "skipped_revoked">,
  signal: AbortSignal,
): Promise<ChannelChatDeliveryOutcome> {
  const startedAt = now();
  const delivery = await settle(deliver, signal);
  signal.throwIfAborted();
  if (!delivery.ok) {
    recordChannelChatDelivery({
      actionType: args.actionType,
      runId: args.runId,
      startedAt,
      success: false,
      outcome: "failed",
    });
    args.log.warn(`Canonical ${args.channelName} delivery failed`, {
      runId: args.runId,
      chatEventId: args.chatEventId,
      error: delivery.error,
    });
    return "failed";
  }
  recordChannelChatDelivery({
    actionType: args.actionType,
    runId: args.runId,
    startedAt,
    success: true,
    outcome: delivery.value,
  });
  if (args.logSkippedRevoked && delivery.value === "skipped_revoked") {
    args.log.debug(
      `Skipped canonical ${args.channelName} delivery after binding revocation`,
      {
        runId: args.runId,
        chatEventId: args.chatEventId,
      },
    );
  }
  return delivery.value;
}
