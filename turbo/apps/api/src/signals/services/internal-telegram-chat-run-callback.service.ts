import { integrationModelRecoveryForDelivery$ } from "./integration-model-recovery.service";
import { db$ } from "../external/db";
import { storeTelegramBotMessage$ } from "./telegram-callback-persistence.service";
import { telegramChatThreadRoutes } from "@okouai/db/schema/telegram-chat-thread-route";
import { telegramOfficialUserLinks } from "@okouai/db/schema/telegram-official-user-link";
import { and, eq } from "drizzle-orm";
import { delay } from "signal-timers";
import { logger } from "../../lib/log";
import { telegramMessages } from "@okouai/db/schema/telegram-message";
import { env } from "../../lib/env";
import {
  buildTelegramResponse,
  escapeHtml,
  splitMessage,
} from "../../lib/telegram-format";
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
import {
  loadAdmissionFailureEvent$,
  loadChannelChatDeliveryRunAndEvent$,
  prepareChannelChatDeliveryContent$,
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
    const botToken = isOfficialTelegramBotId(args.target.installationId)
      ? getOfficialTelegramBotConfig().botToken
      : undefined;
    if (!botToken) {
      return undefined;
    }
    const baseQuery = get(db$)
      .select({ id: telegramOfficialUserLinks.id })
      .from(telegramOfficialUserLinks);
    const [link] = await (
      args.target.rootMessageId !== null
        ? baseQuery.innerJoin(
            telegramChatThreadRoutes,
            and(
              eq(
                telegramChatThreadRoutes.telegramOfficialUserLinkId,
                telegramOfficialUserLinks.id,
              ),
              eq(telegramChatThreadRoutes.chatId, args.target.chatId),
              eq(
                telegramChatThreadRoutes.rootMessageId,
                args.target.rootMessageId,
              ),
              eq(telegramChatThreadRoutes.chatThreadId, args.chatThreadId),
            ),
          )
        : baseQuery
    )
      .where(
        and(
          eq(telegramOfficialUserLinks.id, args.target.userLinkId),
          eq(telegramOfficialUserLinks.userId, args.userId),
          eq(telegramOfficialUserLinks.orgId, args.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return link
      ? { botToken, ownerLink: { kind: "official", id: link.id } }
      : undefined;
  },
);

function rejectionCategory(description: string | undefined) {
  const reason = description?.toLowerCase() ?? "";
  if (
    reason.includes("parse entities") ||
    reason.includes("parse message text")
  ) {
    return "entities";
  }
  if (reason.includes("reply") && reason.includes("not found")) {
    return "reply_target";
  }
  if (reason.includes("message thread not found")) {
    return "thread";
  }
  if (reason.includes("message is too long")) {
    return "length";
  }
  return "other";
}

const sendTelegramTaskLink$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly chatThreadId: string;
      readonly target: TelegramDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<"sent" | "failed" | "skipped_revoked"> => {
    const { target } = args;
    const [source] = await get(db$)
      .select({ text: telegramMessages.text })
      .from(telegramMessages)
      .where(
        and(
          eq(telegramMessages.officialOrgId, args.orgId),
          eq(telegramMessages.officialUserLinkId, target.userLinkId),
          eq(telegramMessages.chatId, target.chatId),
          eq(telegramMessages.messageId, target.messageId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    const binding = await set(loadTelegramDeliveryBinding$, args, signal);
    if (!binding) {
      return "skipped_revoked";
    }
    const label = source?.text?.trim().replace(/\s+/gu, " ") || "View task";
    const chars = Array.from(label);
    const title =
      chars.length > 100 ? chars.slice(0, 99).join("") + "…" : label;
    const url = `${env("APP_URL")}/chats/${args.chatThreadId}`;
    // The original reply target may be gone. Never leave the original topic.
    const notice = await sendMessage(
      binding.botToken,
      target.chatId,
      `Telegram couldn’t display the full reply. View the result in Okou:\n<a href="${escapeHtml(url)}">${escapeHtml(title)}</a>`,
      { messageThreadId: target.messageThreadId },
    );
    signal.throwIfAborted();
    if (
      notice.kind === "telegram-error" ||
      notice.messageId === 0 ||
      notice.chatId !== target.chatId
    ) {
      return "failed";
    }
    return "sent";
  },
);

interface TelegramDeliveryProgress {
  stage: "prepare" | "send_message" | "after_receipt" | "persist_reply";
  totalChunks?: number;
  rejectionCategory?: ReturnType<typeof rejectionCategory>;
  taskLink?: "sent" | "failed" | "skipped_revoked";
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
      sendChatAction(binding.botToken, args.target.chatId),
      signal,
    );
    const { content, modelRecoveryEventId } = await set(
      prepareChannelChatDeliveryContent$,
      {
        ...run,
        chatEventId: args.chatEventId,
        content: messageContent,
        error: messageError,
        runFailureId,
      },
      signal,
    );
    const sent = await sendTelegramCompletionMessages(
      {
        botToken: binding.botToken,
        target: args.target,
        htmlOutput: buildTelegramResponse(content),
        modelRecoveryEventId,
        progress: args.progress,
      },
      signal,
    );
    if (sent.kind === "telegram-error") {
      if (
        args.status === "completed" &&
        sent.reason === "provider_rejected" &&
        sent.status === 400
      ) {
        args.progress.rejectionCategory = rejectionCategory(sent.description);
        // A notice receipt must never count as a delivered answer chunk.
        const notice = await settle(
          set(sendTelegramTaskLink$, { ...run, target: args.target }, signal),
          signal,
        );
        args.progress.taskLink = notice.ok ? notice.value : "failed";
      }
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
        rejectionCategory: progress.rejectionCategory,
        taskLink: progress.taskLink,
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
    { set },
    args: {
      readonly chatThreadId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly target: TelegramDeliveryTarget;
      readonly chatEventId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const event = await set(loadAdmissionFailureEvent$, args, signal);
    if (!event) {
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
