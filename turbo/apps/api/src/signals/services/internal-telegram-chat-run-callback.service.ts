import { formatIntegrationChatMessage$ } from "./integration-run-errors.service";
import { integrationModelRecoveryForDelivery$ } from "./integration-model-recovery.service";
import { db$, writeDb$ } from "../external/db";
import { storeTelegramBotMessage$ } from "./telegram-callback-persistence.service";
import { agentRunCallbacks } from "@okouai/db/runtime/agent-run-callback";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { telegramChatThreadRoutes } from "@okouai/db/schema/telegram-chat-thread-route";
import { telegramOfficialUserLinks } from "@okouai/db/schema/telegram-official-user-link";
import { and, eq, isNotNull } from "drizzle-orm";
import { delay } from "signal-timers";
import { logger } from "../../lib/log";
import { buildTelegramResponse, splitMessage } from "../../lib/telegram-format";
import { command } from "ccstate";
import { recordSandboxOperation } from "../external/sandbox-op-log";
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
import {
  bestEffort,
  isAbortError,
  onRejection,
  settleIncludingAbort,
} from "../utils";
import {
  telegramChatCallbackPayloadSchema,
  type TelegramDeliveryTarget,
} from "./telegram-chat-callback-payload";
import {
  type TelegramOwnerLink,
  persistTelegramReplyChainRoute$,
} from "./telegram-chat-ingress.service";
import { chatEventTypeIn } from "./chat-event-type.service";
import {
  canonicalChatEventContent,
  canonicalChatEventDeliveryContent,
  canonicalChatEventError,
  canonicalChatEventRunFailureId,
} from "./canonical-chat-event-read.service";

const L = logger("InternalCallbacksTelegramChat");
const TELEGRAM_COMPLETION_CHUNK_THROTTLE_MS = 1100;

interface ClaimedTelegramChatDelivery {
  readonly runId: string;
  readonly payload: unknown;
}

interface TelegramChatRunContext {
  readonly userId: string;
  readonly orgId: string;
  readonly chatThreadId: string;
}

interface TelegramOwnerBinding {
  readonly botToken: string;
  readonly ownerLink: TelegramOwnerLink;
}

function recordDelivery(args: {
  readonly runId: string;
  readonly startedAt: number;
  readonly success: boolean;
  readonly outcome: "delivered" | "failed" | "skipped_revoked";
}): void {
  recordSandboxOperation({
    sandboxType: "chat",
    actionType: "telegram_chat_delivery",
    durationMs: Math.max(0, now() - args.startedAt),
    success: args.success,
    runId: args.runId,
    dimensions: { outcome: args.outcome },
  });
}

function telegramOwnerWhere(ownerLink: TelegramOwnerLink) {
  return eq(telegramChatThreadRoutes.telegramOfficialUserLinkId, ownerLink.id);
}

/** Preserve the route read outcome; the existing delivery checks own cancellation. */
const loadTelegramDeliveryRoute$ = command(
  async (
    { get },
    args: {
      readonly ownerLink: TelegramOwnerLink;
      readonly chatId: string;
      readonly rootMessageId: string;
      readonly chatThreadId: string;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const db = get(db$);
    return await db
      .select({ id: telegramChatThreadRoutes.id })
      .from(telegramChatThreadRoutes)
      .where(
        and(
          telegramOwnerWhere(args.ownerLink),
          eq(telegramChatThreadRoutes.chatId, args.chatId),
          eq(telegramChatThreadRoutes.rootMessageId, args.rootMessageId),
          eq(telegramChatThreadRoutes.chatThreadId, args.chatThreadId),
        ),
      )
      .limit(1);
  },
);

const loadTelegramChatDeliveryContext$ = command(
  async (
    { get, set },
    args: {
      readonly callback: ClaimedTelegramChatDelivery;
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const payload = telegramChatCallbackPayloadSchema.parse(
      args.callback.payload,
    );
    const [run] = await db
      .select({
        userId: agentRuns.userId,
        orgId: agentRuns.orgId,
        chatThreadId: agentRuns.chatThreadId,
      })
      .from(agentRuns)
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, agentRuns.chatThreadId),
          eq(chatThreads.orgId, agentRuns.orgId),
          eq(chatThreads.userId, agentRuns.userId),
        ),
      )
      .where(
        and(
          eq(agentRuns.id, args.callback.runId),
          eq(agentRuns.triggerSource, "telegram"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!run?.chatThreadId) {
      throw new Error("Telegram chat delivery run context is unavailable");
    }
    const runContext: TelegramChatRunContext = {
      userId: run.userId,
      orgId: run.orgId,
      chatThreadId: run.chatThreadId,
    };

    const [event] = await db
      .select({
        content: canonicalChatEventDeliveryContent(),
        error: canonicalChatEventError(),
        runFailureId: canonicalChatEventRunFailureId(),
      })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.id, payload.chatEventId),
          eq(chatEvents.runId, args.callback.runId),
          eq(chatEvents.chatThreadId, run.chatThreadId),
          chatEventTypeIn([
            "output.message",
            "output.error",
            "run.failed",
            "run.cancelled",
          ]),
          isNotNull(canonicalChatEventDeliveryContent()),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!event?.content) {
      throw new Error("Telegram chat delivery message is unavailable");
    }

    let binding: TelegramOwnerBinding | undefined;
    // Only the official shared bot can deliver run callbacks.
    if (isOfficialTelegramBotId(payload.installationId)) {
      const [link] = await db
        .select({ id: telegramOfficialUserLinks.id })
        .from(telegramOfficialUserLinks)
        .where(
          and(
            eq(telegramOfficialUserLinks.id, payload.userLinkId),
            eq(telegramOfficialUserLinks.userId, runContext.userId),
            eq(telegramOfficialUserLinks.orgId, runContext.orgId),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      const botToken = getOfficialTelegramBotConfig().botToken;
      binding =
        link && botToken
          ? {
              botToken,
              ownerLink: { kind: "official", id: link.id },
            }
          : undefined;
    }
    signal.throwIfAborted();
    if (binding) {
      if (payload.rootMessageId !== null) {
        const [route] = await set(
          loadTelegramDeliveryRoute$,
          {
            ownerLink: binding.ownerLink,
            chatId: payload.chatId,
            rootMessageId: payload.rootMessageId,
            chatThreadId: runContext.chatThreadId,
          },
          signal,
        );
        const routeBindsRun = route !== undefined;
        if (!routeBindsRun) {
          return {
            payload,
            run: runContext,
            messageContent: event.content,
            messageError: event.error,
            runFailureId: event.runFailureId,
          };
        }
      }
    }
    return {
      payload,
      run: runContext,
      messageContent: event.content,
      messageError: event.error,
      runFailureId: event.runFailureId,
      binding,
    };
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

async function deleteThinkingMessageIfPresent(args: {
  readonly botToken: string;
  readonly target: TelegramDeliveryTarget;
}): Promise<void> {
  if (!args.target.thinkingMessageId) {
    return;
  }
  await bestEffort(
    deleteMessage(
      args.botToken,
      args.target.chatId,
      Number(args.target.thinkingMessageId),
    ),
  );
}

const persistTelegramChatDelivery$ = command(
  async (
    { set },
    args: {
      readonly run: Pick<TelegramChatRunContext, "orgId" | "chatThreadId">;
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
        orgId: args.run.orgId,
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
        chatThreadId: args.run.chatThreadId,
        runStatus: args.status,
        currentTime: nowDate(),
      });
    }
    return "delivered";
  },
);

const deliverClaimedTelegramChatCallback$ = command(
  async (
    { set },
    args: {
      readonly callback: ClaimedTelegramChatDelivery;
      readonly progress: TelegramDeliveryProgress;
      readonly status: "completed" | "failed";
    },
    signal: AbortSignal,
  ): Promise<"delivered" | "skipped_revoked"> => {
    const {
      payload,
      run,
      messageContent,
      messageError,
      runFailureId,
      binding,
    } = await set(loadTelegramChatDeliveryContext$, args, signal);
    if (!binding) {
      return "skipped_revoked";
    }

    await deleteThinkingMessageIfPresent({
      botToken: binding.botToken,
      target: payload,
    });
    signal.throwIfAborted();
    await bestEffort(
      sendChatAction(binding.botToken, payload.chatId, "typing"),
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
    const responseText =
      args.status === "completed" ? messageContent : undefined;
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      {
        ...run,
        eventId: payload.chatEventId,
        runFailureId,
        error: messageError,
      },
      signal,
    );
    const sent = await sendTelegramCompletionMessages(
      {
        botToken: binding.botToken,
        target: payload,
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
      run,
      target: payload,
      ownerLink: binding.ownerLink,
      botReplyMessageIds: sent.messageIds,
      responseText,
      status: args.status,
    });
  },
);

/** Preserve the claimed outcome even if cancellation arrives during the write. */
const claimTelegramChatDelivery$ = command(
  async (
    { set },
    callbackId: string,
    signal: AbortSignal,
  ): Promise<readonly ClaimedTelegramChatDelivery[]> => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    return await db
      .update(agentRunCallbacks)
      .set({ attempts: 1 })
      .where(
        and(
          eq(agentRunCallbacks.id, callbackId),
          eq(agentRunCallbacks.internalKind, "telegram:chat"),
          eq(agentRunCallbacks.status, "pending"),
          eq(agentRunCallbacks.attempts, 0),
        ),
      )
      .returning({
        runId: agentRunCallbacks.runId,
        payload: agentRunCallbacks.payload,
      });
  },
);

const tryTelegramChatDelivery$ = command(
  (
    { set },
    callback: ClaimedTelegramChatDelivery,
    status: "completed" | "failed",
    progress: TelegramDeliveryProgress,
    signal: AbortSignal,
  ) => {
    return settleIncludingAbort(
      set(
        deliverClaimedTelegramChatCallback$,
        { callback, status, progress },
        signal,
      ),
    );
  },
);

/** The existing terminal write remains awaited after delivery, including abort. */
const completeTelegramChatDelivery$ = command(
  async (
    { set },
    args: {
      readonly callbackId: string;
      readonly runId: string;
      readonly startedAt: number;
      readonly runStatus: "completed" | "failed";
      readonly progress: TelegramDeliveryProgress;
    },
    delivery: Awaited<ReturnType<typeof tryTelegramChatDelivery$.write>>,
  ): Promise<void> => {
    const db = set(writeDb$);
    const { progress } = args;
    const receipts = {
      callbackId: args.callbackId,
      runId: args.runId,
      runStatus: args.runStatus,
      confirmedChunks: progress.messageIds.length,
      totalChunks: progress.totalChunks,
    };
    if (!delivery.ok) {
      const failure =
        delivery.error instanceof TelegramSendFailure
          ? delivery.error
          : undefined;
      L.warn("Canonical Telegram delivery failed", {
        ...receipts,
        stage: progress.stage,
        reason:
          failure?.reason ??
          (isAbortError(delivery.error) ? "aborted" : "internal_error"),
        httpStatus: failure?.httpStatus,
        transportCode: failure?.transportCode,
      });
    }
    const status = delivery.ok ? "delivered" : "failed";
    const outcome = delivery.ok ? delivery.value : "failed";
    await onRejection(
      db
        .update(agentRunCallbacks)
        .set({ status })
        .where(eq(agentRunCallbacks.id, args.callbackId)),
      () => {
        L.warn("Could not settle Telegram delivery callback", {
          ...receipts,
          stage: "settle_callback",
          outcome,
        });
      },
    );
    recordDelivery({
      runId: args.runId,
      startedAt: args.startedAt,
      success: delivery.ok,
      outcome,
    });
  },
);

export const dispatchTelegramChatDeliveryOnce$ = command(
  async (
    { set },
    callbackId: string,
    status: "completed" | "failed",
    signal: AbortSignal,
  ): Promise<void> => {
    const startedAt = now();
    const [callback] = await set(
      claimTelegramChatDelivery$,
      callbackId,
      signal,
    );
    if (!callback) {
      return;
    }
    const progress: TelegramDeliveryProgress = {
      stage: "prepare",
      messageIds: [],
    };
    const delivery = await set(
      tryTelegramChatDelivery$,
      callback,
      status,
      progress,
      signal,
    );
    return await set(
      completeTelegramChatDelivery$,
      {
        callbackId,
        runId: callback.runId,
        startedAt,
        runStatus: status,
        progress,
      },
      delivery,
    );
  },
);

interface TelegramChatAdmissionFailureArgs {
  readonly chatThreadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly target: TelegramDeliveryTarget;
  readonly chatEventId: string;
}

export const deliverTelegramChatAdmissionFailure$ = command(
  async (
    { get, set },
    args: TelegramChatAdmissionFailureArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = get(db$);
    const [event] = await db
      .select({ content: canonicalChatEventContent() })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.id, args.chatEventId),
          eq(chatEvents.chatThreadId, args.chatThreadId),
          chatEventTypeIn(["output.error"]),
          isNotNull(canonicalChatEventContent()),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!event?.content) {
      return;
    }
    let binding: TelegramOwnerBinding | undefined;
    // Only the official shared bot can deliver run callbacks.
    if (isOfficialTelegramBotId(args.target.installationId)) {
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
      binding =
        link && botToken
          ? {
              botToken,
              ownerLink: { kind: "official", id: link.id },
            }
          : undefined;
    }
    if (!binding) {
      return;
    }
    if (args.target.rootMessageId !== null) {
      const [route] = await set(
        loadTelegramDeliveryRoute$,
        {
          ownerLink: binding.ownerLink,
          chatId: args.target.chatId,
          rootMessageId: args.target.rootMessageId,
          chatThreadId: args.chatThreadId,
        },
        signal,
      );
      const routeBindsRun = route !== undefined;
      if (!routeBindsRun) {
        return;
      }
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
      run: { orgId: args.orgId, chatThreadId: args.chatThreadId },
      target: args.target,
      ownerLink: binding.ownerLink,
      botReplyMessageIds: sent.messageIds,
      responseText: undefined,
      status: "failed",
    });
  },
);
