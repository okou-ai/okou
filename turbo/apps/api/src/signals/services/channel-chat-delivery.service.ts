import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command, computed, type Computed } from "ccstate";
import { and, eq, isNotNull } from "drizzle-orm";
import { alias, type AnyPgColumn } from "drizzle-orm/pg-core";

import { now } from "../../lib/time";
import { db$ } from "../external/db";
import { recordSandboxOperation } from "../external/sandbox-op-log";
import { settle } from "../utils";
import {
  canonicalChatEventContent,
  canonicalChatEventDeliveryContent,
  canonicalChatEventError,
  canonicalChatEventRunFailureId,
  canonicalChatInputModelSelection,
} from "./canonical-chat-event-read.service";
import { chatEventTypeIn } from "./chat-event-type.service";
import { integrationModelRecoveryForDelivery$ } from "./integration-model-recovery.service";
import { formatIntegrationChatMessage$ } from "./integration-run-errors.service";

const runEvents = alias(chatEvents, "run_events");

export type ChannelChatDeliveryOutcome =
  "delivered" | "failed" | "skipped_revoked";

export interface IntegrationLaunchSource {
  readonly eventId: string;
  readonly chatThreadId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly contextId?: string;
}

export function requireNonNullFields<
  T extends Record<string, unknown>,
  const K extends readonly (keyof T)[],
>(
  row: T | undefined,
  keys: K,
): (T & { readonly [P in K[number]]: NonNullable<T[P]> }) | null {
  if (!row) {
    return null;
  }
  for (const key of keys) {
    if (row[key] === null || row[key] === undefined) {
      return null;
    }
  }
  return row as T & { readonly [P in K[number]]: NonNullable<T[P]> };
}

export function chatEventContextJoinCondition(
  contextIdColumn: AnyPgColumn,
  contextThreadIdColumn: AnyPgColumn,
) {
  return and(
    eq(contextIdColumn, chatEvents.contextId),
    eq(contextThreadIdColumn, chatEvents.chatThreadId),
  );
}

export function chatThreadOwnerJoinCondition(
  args: { readonly orgId: string; readonly userId: string },
  threadIdColumn: AnyPgColumn = chatEvents.chatThreadId,
) {
  return and(
    eq(chatThreads.id, threadIdColumn),
    eq(chatThreads.orgId, args.orgId),
    eq(chatThreads.userId, args.userId),
  );
}

export function chatEventLaunchWhere(
  args: {
    readonly eventId: string;
    readonly chatThreadId: string;
    readonly contextId?: string;
  },
  contextType:
    | "slack"
    | "feishu"
    | "teams"
    | "telegram"
    | "agentphone"
    | "discord"
    | "email",
  contextIdColumn?: AnyPgColumn,
) {
  return and(
    eq(chatEvents.id, args.eventId),
    eq(chatEvents.chatThreadId, args.chatThreadId),
    eq(chatEvents.contextType, contextType),
    args.contextId === undefined || !contextIdColumn
      ? undefined
      : eq(contextIdColumn, args.contextId),
  );
}

export function createQueuedDelivery<TContext, TDelivery>(
  context$: Computed<Promise<TContext | null>>,
  toDelivery: (context: TContext) => TDelivery | null,
) {
  return computed(async (get) => {
    const context = await get(context$);
    return context ? toDelivery(context) : null;
  });
}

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

export const loadAdmissionFailureEvent$ = command(
  async (
    { get },
    args: {
      readonly chatEventId: string;
      readonly chatThreadId: string;
    },
    signal: AbortSignal,
  ) => {
    const [event] = await get(db$)
      .select({
        content: canonicalChatEventContent(),
        error: canonicalChatEventError(),
      })
      .from(chatEvents)
      .where(admissionFailureEventCondition(args))
      .limit(1);
    signal.throwIfAborted();
    return event?.content
      ? { content: event.content, error: event.error }
      : null;
  },
);

export const prepareChannelChatDeliveryContent$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly chatThreadId: string;
      readonly chatEventId: string;
      readonly content: string;
      readonly error: string | null;
      readonly runFailureId: string | null;
    },
    signal: AbortSignal,
  ) => {
    const content = await set(
      formatIntegrationChatMessage$,
      {
        orgId: args.orgId,
        userId: args.userId,
        content: args.content,
        error: args.error,
        runFailureId: args.runFailureId,
      },
      signal,
    );
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      {
        orgId: args.orgId,
        userId: args.userId,
        chatThreadId: args.chatThreadId,
        eventId: args.chatEventId,
        runFailureId: args.runFailureId,
        error: args.error,
      },
      signal,
    );
    return { content, modelRecoveryEventId: recovery?.eventId };
  },
);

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
        runModelSelection: canonicalChatInputModelSelection(
          runEvents.modelSelection,
        ),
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
      runModelSelection: row.runModelSelection,
      messageContent: row.content,
      messageError: row.error,
      runFailureId: row.runFailureId,
      failureReason: row.failureReason,
    };
  },
);

export function recordChannelChatDelivery(args: {
  readonly actionType:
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
    readonly actionType?:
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
    if (args.actionType) {
      recordChannelChatDelivery({
        actionType: args.actionType,
        runId: args.runId,
        startedAt,
        success: false,
        outcome: "failed",
      });
    }
    args.log.warn(`Canonical ${args.channelName} delivery failed`, {
      runId: args.runId,
      chatEventId: args.chatEventId,
      error: delivery.error,
    });
    return "failed";
  }
  if (args.actionType) {
    recordChannelChatDelivery({
      actionType: args.actionType,
      runId: args.runId,
      startedAt,
      success: true,
      outcome: delivery.value,
    });
  }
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
