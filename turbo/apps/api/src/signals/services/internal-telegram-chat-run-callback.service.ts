import { formatIntegrationChatMessage$ } from "./integration-run-errors.service";
import { integrationModelRecoveryForDelivery$ } from "./integration-model-recovery.service";
import { db$ } from "../external/db";
import { storeTelegramBotMessage$ } from "./telegram-callback-persistence.service";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { telegramChatThreadRoutes } from "@okouai/db/schema/telegram-chat-thread-route";
import { telegramOfficialUserLinks } from "@okouai/db/schema/telegram-official-user-link";
import { and, eq } from "drizzle-orm";
import { delay } from "signal-timers";
import { logger } from "../../lib/log";
import { buildTelegramResponse, splitMessage } from "../../lib/telegram-format";
import { command } from "ccstate";
import {
  deleteMessage,
  sendChatAction,
  sendMessage,
  type SendTelegramMessageResult,
  TelegramSendFailure,
} from "../external/telegram-client";
import {
  getOfficialTelegramBotConfig,
  isOfficialTelegramBotId,
} from "../external/telegram-official";
import { now, nowDate } from "../../lib/time";
import { bestEffort, isAbortError, settle } from "../utils";
import type { TelegramDeliveryTarget } from "./telegram-chat-callback-payload";
import {
  type TelegramOwnerLink,
  persistTelegramReplyChainRoute$,
} from "./telegram-chat-ingress.service";
import { canonicalChatEventContent } from "./canonical-chat-event-read.service";
import {
  admissionFailureEventCondition,
  loadChannelChatDeliveryRunAndEvent$,
  recordChannelChatDelivery,
} from "./channel-chat-delivery.service";

const L = logger("InternalCallbacksTelegramChat");
const TELEGRAM_COMPLETION_CHUNK_THROTTLE_MS = 1100;

interface TelegramOwnerBinding {
  readonly botToken: string;
  readonly ownerLink: TelegramOwnerLink;
}

const loadTelegramDeliveryBinding$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly chatThreadId: string;
      readonly target: TelegramDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<TelegramOwnerBinding | undefined> => {
    // Only the official shared bot can deliver run callbacks.
    if (!isOfficialTelegramBotId(args.target.installationId)) {
      return undefined;
    }
    const db = get(db$);
    const [link] = await db
      .select({ id: telegramOfficialUserLinks.id })
      .from(telegramOfficialUserLinks)
      .where(
        and(
          eq(telegramOfficialUserLinks.id, args.target.userLinkId),
          eq(telegramOfficialUserLinks.userId, args.userId),
          eq(telegramOfficialUserLinks.orgId, args.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    const botToken = getOfficialTelegramBotConfig().botToken;
    if (!link || !botToken) {
      return undefined;
    }
    const ownerLink: TelegramOwnerLink = { kind: "official", id: link.id };
    if (args.target.rootMessageId !== null) {
      const [route] = await db
        .select({ id: telegramChatThreadRoutes.id })
        .from(telegramChatThreadRoutes)
        .where(
          and(
            eq(
              telegramChatThreadRoutes.telegramOfficialUserLinkId,
              ownerLink.id,
            ),
            eq(telegramChatThreadRoutes.chatId, args.target.chatId),
            eq(
              telegramChatThreadRoutes.rootMessageId,
              args.target.rootMessageId,
            ),
            eq(telegramChatThreadRoutes.chatThreadId, args.chatThreadId),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (!route) {
        return undefined;
      }
    }
    return { botToken, ownerLink };
  },
);

interface TelegramDeliveryProgress {
  stage: "prepare" | "send_message" | "after_receipt" | "persist_reply";
  totalChunks?: number;
  readonly messageIds: number[];
}

async function sendTelegramCompletionMessages(
  args: {
    readonly botToken: string;
    readonly target: TelegramDeliveryTarget;
    readonly htmlOutput: string;
    readonly modelRecoveryEventId?: string;
    readonly progress?: TelegramDeliveryProgress;
  },
  signal: AbortSignal,
): Promise<
  | { readonly kind: "ok"; readonly messageIds: readonly number[] }
  | Extract<SendTelegramMessageResult, { kind: "telegram-error" }>
> {
  const progress: TelegramDeliveryProgress = args.progress ?? {
    stage: "prepare",
    messageIds: [],
  };
  const chunks = splitMessage(args.htmlOutput);
  progress.totalChunks = chunks.length;
  for (const [index, chunk] of chunks.entries()) {
    if (index > 0) {
      await delay(TELEGRAM_COMPLETION_CHUNK_THROTTLE_MS, { signal });
    }
    signal.throwIfAborted();
    progress.stage = "send_message";
    const sent = await sendMessage(args.botToken, args.target.chatId, chunk, {
      replyToMessageId: Number(args.target.messageId),
      messageThreadId: args.target.messageThreadId,
      ...(index === 0 && args.modelRecoveryEventId
        ? {
            replyMarkup: {
              inline_keyboard: [
                [
                  {
                    text: "Switch model",
                    callback_data: `mr:${args.modelRecoveryEventId}`,
                  },
                ],
              ],
            },
          }
        : {}),
    });
    if (sent.kind === "telegram-error") {
      return sent;
    }
    // A zero ID is an unusable, scheduled message. Neither it nor a receipt
    // for a different chat confirms delivery of this chunk to the target.
    if (sent.messageId === 0 || sent.chatId !== args.target.chatId) {
      throw new TelegramSendFailure("invalid_receipt", 200);
    }
    progress.messageIds.push(sent.messageId);
    progress.stage = "after_receipt";
    signal.throwIfAborted();
  }
  return { kind: "ok", messageIds: progress.messageIds };
}

const persistTelegramChatDelivery$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly chatThreadId: string;
      readonly target: TelegramDeliveryTarget;
      readonly ownerLink: TelegramOwnerLink;
      readonly botReplyMessageIds: readonly number[];
      readonly responseText: string | undefined;
      readonly status: "completed" | "failed";
    },
  ): Promise<"delivered"> => {
    const firstMessageId = args.botReplyMessageIds[0];
    if (firstMessageId === undefined) {
      return "delivered";
    }
    await set(storeTelegramBotMessage$, {
      scope: {
        orgId: args.orgId,
        userLinkId: args.target.userLinkId,
      },
      chatId: args.target.chatId,
      messageId: firstMessageId,
      text: args.responseText,
    });
    const replyMessageIds = args.target.isDM
      ? args.botReplyMessageIds
      : [firstMessageId];
    for (const messageId of replyMessageIds) {
      await set(persistTelegramReplyChainRoute$, {
        ownerLink: args.ownerLink,
        chatId: args.target.chatId,
        previousRootMessageId: args.target.rootMessageId,
        isDirectMessage: args.target.isDM,
        botReplyMessageId: String(messageId),
        chatThreadId: args.chatThreadId,
        runStatus: args.status,
        currentTime: nowDate(),
      });
    }
    return "delivered";
  },
);

const deliverTelegramChatReply$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly chatEventId: string;
      readonly target: TelegramDeliveryTarget;
      readonly progress: TelegramDeliveryProgress;
      readonly status: "completed" | "failed";
    },
    signal: AbortSignal,
  ): Promise<"delivered" | "skipped_revoked"> => {
    const { run, messageContent, messageError, runFailureId } = await set(
      loadChannelChatDeliveryRunAndEvent$,
      {
        channelLabel: "Telegram",
        contextType: "telegram",
        runId: args.runId,
        chatEventId: args.chatEventId,
      },
      signal,
    );
    const binding = await set(
      loadTelegramDeliveryBinding$,
      { ...run, target: args.target },
      signal,
    );
    if (!binding) {
      return "skipped_revoked";
    }

    if (args.target.thinkingMessageId) {
      await bestEffort(
        deleteMessage(
          binding.botToken,
          args.target.chatId,
          Number(args.target.thinkingMessageId),
        ),
      );
    }
    signal.throwIfAborted();
    await bestEffort(
      sendChatAction(binding.botToken, args.target.chatId, "typing"),
      signal,
    );
    const content = await set(
      formatIntegrationChatMessage$,
      {
        orgId: run.orgId,
        userId: run.userId,
        content: messageContent,
        error: messageError,
        runFailureId,
      },
      signal,
    );
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      {
        ...run,
        eventId: args.chatEventId,
        runFailureId,
        error: messageError,
      },
      signal,
    );
    const sent = await sendTelegramCompletionMessages(
      {
        botToken: binding.botToken,
        target: args.target,
        htmlOutput: buildTelegramResponse(content),
        modelRecoveryEventId: recovery?.eventId,
        progress: args.progress,
      },
      signal,
    );
    if (sent.kind === "telegram-error") {
      throw new TelegramSendFailure(sent.reason, sent.status);
    }
    args.progress.stage = "persist_reply";
    return await set(persistTelegramChatDelivery$, {
      orgId: run.orgId,
      chatThreadId: run.chatThreadId,
      target: args.target,
      ownerLink: binding.ownerLink,
      botReplyMessageIds: sent.messageIds,
      responseText: args.status === "completed" ? messageContent : undefined,
      status: args.status,
    });
  },
);

export const dispatchTelegramChatDeliveryOnce$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly chatEventId: string;
      readonly target: TelegramDeliveryTarget;
      readonly status: "completed" | "failed";
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const startedAt = now();
    const progress: TelegramDeliveryProgress = {
      stage: "prepare",
      messageIds: [],
    };
    const delivery = await settle(
      set(deliverTelegramChatReply$, { ...args, progress }, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!delivery.ok) {
      const failure =
        delivery.error instanceof TelegramSendFailure
          ? delivery.error
          : undefined;
      L.warn("Canonical Telegram delivery failed", {
        runId: args.runId,
        chatEventId: args.chatEventId,
        runStatus: args.status,
        confirmedChunks: progress.messageIds.length,
        totalChunks: progress.totalChunks,
        stage: progress.stage,
        reason:
          failure?.reason ??
          (isAbortError(delivery.error) ? "aborted" : "internal_error"),
        httpStatus: failure?.httpStatus,
        transportCode: failure?.transportCode,
      });
    }
    recordChannelChatDelivery({
      actionType: "telegram_chat_delivery",
      runId: args.runId,
      startedAt,
      success: delivery.ok,
      outcome: delivery.ok ? delivery.value : "failed",
    });
  },
);

export const deliverTelegramChatAdmissionFailure$ = command(
  async (
    { get, set },
    args: {
      readonly chatThreadId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly target: TelegramDeliveryTarget;
      readonly chatEventId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const [event] = await get(db$)
      .select({ content: canonicalChatEventContent() })
      .from(chatEvents)
      .where(admissionFailureEventCondition(args))
      .limit(1);
    signal.throwIfAborted();
    if (!event?.content) {
      return;
    }
    const binding = await set(loadTelegramDeliveryBinding$, args, signal);
    if (!binding) {
      return;
    }
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      { ...args, eventId: args.chatEventId, admissionFailure: true },
      signal,
    );
    const sent = await sendTelegramCompletionMessages(
      {
        botToken: binding.botToken,
        target: args.target,
        htmlOutput: buildTelegramResponse(event.content),
        modelRecoveryEventId: recovery?.eventId,
      },
      signal,
    );
    if (sent.kind === "telegram-error") {
      signal.throwIfAborted();
      throw new Error(
        `Telegram API error: ${sent.description ?? `HTTP ${sent.status}`}`,
      );
    }
    await set(persistTelegramChatDelivery$, {
      orgId: args.orgId,
      chatThreadId: args.chatThreadId,
      target: args.target,
      ownerLink: binding.ownerLink,
      botReplyMessageIds: sent.messageIds,
      responseText: undefined,
      status: "failed",
    });
  },
);
