import { db$ } from "../external/db";
import { command, computed } from "ccstate";
import { OFFICIAL_TELEGRAM_BOT_ID } from "@okouai/api-contracts/contracts/integrations-telegram";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatTelegramContext } from "@okouai/db/schema/chat-telegram-context";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { telegramOfficialUserLinks } from "@okouai/db/schema/telegram-official-user-link";
import { and, eq } from "drizzle-orm";

import { getOfficialTelegramBotConfig } from "../external/telegram-official";
import { telegramDeliveryTargetSchema } from "./telegram-chat-callback-payload";
import type { ActivePromptSource } from "./active-input-prompt.service";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import {
  chatEventContextJoinCondition,
  chatEventLaunchWhere,
  chatThreadOwnerJoinCondition,
  createQueuedDelivery,
  type IntegrationLaunchSource,
  requireNonNullFields,
} from "./channel-chat-delivery.service";
import { resolveIntegrationNotePrompt } from "./integration-note-prompt.service";
import { buildTelegramPrompt } from "./telegram-prompt";

type TelegramLaunchContextRow = Pick<
  typeof chatTelegramContext.$inferSelect,
  | "chatId"
  | "messageId"
  | "messageThreadId"
  | "messageText"
  | "threadContext"
  | "rootMessageId"
  | "thinkingMessageId"
  | "chatType"
  | "senderUserId"
  | "senderDisplayName"
  | "senderUsername"
  | "senderLanguage"
> & {
  readonly userLinkId: string;
};

function requiredTelegramLaunchContext(
  row: TelegramLaunchContextRow | undefined,
) {
  return requireNonNullFields(row, ["messageText", "threadContext"]);
}

export type TelegramThreadContext = ReturnType<
  typeof requiredTelegramLaunchContext
>;

export function createTelegramLaunchContext(args: IntegrationLaunchSource) {
  return computed(async (get): Promise<TelegramThreadContext> => {
    const db = get(db$);
    const [row] = await db
      .select({
        chatId: chatTelegramContext.chatId,
        messageId: chatTelegramContext.messageId,
        messageThreadId: chatTelegramContext.messageThreadId,
        messageText: chatTelegramContext.messageText,
        threadContext: chatTelegramContext.threadContext,
        rootMessageId: chatTelegramContext.rootMessageId,
        thinkingMessageId: chatTelegramContext.thinkingMessageId,
        userLinkId: telegramOfficialUserLinks.id,
        chatType: chatTelegramContext.chatType,
        senderUserId: chatTelegramContext.senderUserId,
        senderDisplayName: chatTelegramContext.senderDisplayName,
        senderUsername: chatTelegramContext.senderUsername,
        senderLanguage: chatTelegramContext.senderLanguage,
      })
      .from(chatEvents)
      .innerJoin(
        chatTelegramContext,
        chatEventContextJoinCondition(
          chatTelegramContext.id,
          chatTelegramContext.chatThreadId,
        ),
      )
      .innerJoin(chatThreads, chatThreadOwnerJoinCondition(args))
      .innerJoin(
        telegramOfficialUserLinks,
        and(
          eq(chatTelegramContext.userLinkKind, "official"),
          eq(telegramOfficialUserLinks.id, chatTelegramContext.userLinkId),
          eq(telegramOfficialUserLinks.userId, args.userId),
          eq(telegramOfficialUserLinks.orgId, args.orgId),
        ),
      )
      .where(chatEventLaunchWhere(args, "telegram", chatTelegramContext.id))
      .limit(1);
    return requiredTelegramLaunchContext(row);
  });
}

export function telegramDeliveryFromContext(
  context: NonNullable<TelegramThreadContext>,
) {
  return telegramDeliveryTargetSchema.parse({
    installationId: OFFICIAL_TELEGRAM_BOT_ID,
    chatId: context.chatId,
    messageId: context.messageId,
    rootMessageId: context.rootMessageId,
    userLinkId: context.userLinkId,
    userLinkKind: "official",
    isDM: context.chatType === "private",
    ...(context.messageThreadId !== null
      ? { messageThreadId: context.messageThreadId }
      : {}),
    ...(context.thinkingMessageId !== null
      ? { thinkingMessageId: context.thinkingMessageId }
      : {}),
  });
}

export function createTelegramQueuedDelivery(args: IntegrationLaunchSource) {
  return createQueuedDelivery(createTelegramLaunchContext(args), (context) => {
    return getOfficialTelegramBotConfig().botId !== null
      ? telegramDeliveryFromContext(context)
      : null;
  });
}

export const loadTelegramActivePrompt$ = command(
  async ({ get }, args: ActivePromptSource) => {
    const context = await get(createTelegramLaunchContext(args));
    if (!context) {
      return null;
    }
    const { botId, botUsername } = getOfficialTelegramBotConfig();
    if (botId === null) {
      return null;
    }
    const prompt = telegramPromptFromContext(
      context,
      { botId, botUsername },
      args.featureSwitchContext,
    );
    // An invalid reply target still disqualifies a follow-up.
    telegramDeliveryFromContext(context);
    return prompt;
  },
);

export function telegramPromptFromContext(
  context: NonNullable<TelegramThreadContext>,
  bot: { readonly botId: string; readonly botUsername: string | null },
  featureSwitchContext: FeatureSwitchContext,
) {
  return {
    prompt: context.messageText,
    appendSystemPrompt: buildTelegramPrompt(
      {
        ...bot,
        chatId: context.chatId,
        chatType: context.chatType,
        messageId: context.messageId,
        rootMessageId: context.rootMessageId,
        messageThreadId: context.messageThreadId,
      },
      resolveIntegrationNotePrompt({
        triggerSource: "telegram",
        featureSwitchContext,
      }),
      context.threadContext,
    ),
  };
}
