import { readPhoneMembershipStart } from "./agentphone-membership.service";
import { clerk$ } from "../external/clerk";
import { db$ } from "../external/db";
import { whatsappUserLinks } from "@okouai/db/schema/whatsapp";
import { agentphoneUserLinks } from "@okouai/db/schema/agentphone-user-link";
import { chatAgentphoneContext } from "@okouai/db/schema/chat-agentphone-context";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, exists, gte, ne, or } from "drizzle-orm";

import { optionalEnv } from "../../lib/env";
import { command, computed } from "ccstate";
import { agentphoneDeliveryTargetSchema } from "./agentphone-chat-callback-payload";
import { buildAgentPhonePrompt } from "./agentphone-prompt";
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

const REQUIRED_AGENTPHONE_LAUNCH_FIELDS = [
  "messageText",
  "threadContext",
  "messageId",
  "rootMessageId",
  "channel",
  "isGroup",
  "phoneHandle",
  "fromNumber",
  "toNumber",
  "userLinkId",
  "agentphoneAgentId",
] as const;

type AgentPhoneLaunchContextRow = Pick<
  typeof chatAgentphoneContext.$inferSelect,
  | "messageText"
  | "threadContext"
  | "messageId"
  | "rootMessageId"
  | "conversationId"
  | "groupId"
  | "channel"
  | "isGroup"
  | "phoneHandle"
  | "fromNumber"
  | "toNumber"
  | "userLinkId"
  | "agentphoneAgentId"
>;

function requiredAgentPhoneLaunchContext(
  row: AgentPhoneLaunchContextRow | undefined,
) {
  return requireNonNullFields(row, REQUIRED_AGENTPHONE_LAUNCH_FIELDS);
}

export type AgentPhoneThreadContext = ReturnType<
  typeof requiredAgentPhoneLaunchContext
>;

export function createAgentPhoneLaunchContext(args: IntegrationLaunchSource) {
  return computed(async (get): Promise<AgentPhoneThreadContext> => {
    const joinedAt = await readPhoneMembershipStart(get(clerk$).users, args);
    if (!joinedAt) {
      return null;
    }
    const db = get(db$);
    const ownedUserLinkExists = (
      table: typeof agentphoneUserLinks | typeof whatsappUserLinks,
    ) => {
      return exists(
        db
          .select({ id: table.id })
          .from(table)
          .where(
            and(
              eq(table.id, chatAgentphoneContext.userLinkId),
              eq(table.userId, args.userId),
              eq(table.orgId, args.orgId),
              gte(table.createdAt, joinedAt),
            ),
          ),
      );
    };
    const [row] = await db
      .select({
        messageText: chatAgentphoneContext.messageText,
        threadContext: chatAgentphoneContext.threadContext,
        messageId: chatAgentphoneContext.messageId,
        rootMessageId: chatAgentphoneContext.rootMessageId,
        conversationId: chatAgentphoneContext.conversationId,
        groupId: chatAgentphoneContext.groupId,
        channel: chatAgentphoneContext.channel,
        isGroup: chatAgentphoneContext.isGroup,
        phoneHandle: chatAgentphoneContext.phoneHandle,
        fromNumber: chatAgentphoneContext.fromNumber,
        toNumber: chatAgentphoneContext.toNumber,
        userLinkId: chatAgentphoneContext.userLinkId,
        agentphoneAgentId: chatAgentphoneContext.agentphoneAgentId,
      })
      .from(chatEvents)
      .innerJoin(
        chatAgentphoneContext,
        chatEventContextJoinCondition(
          chatAgentphoneContext.id,
          chatAgentphoneContext.chatThreadId,
        ),
      )
      .innerJoin(chatThreads, chatThreadOwnerJoinCondition(args))
      .where(
        and(
          chatEventLaunchWhere(args, "agentphone", chatAgentphoneContext.id),
          or(
            and(
              ne(chatAgentphoneContext.channel, "whatsapp"),
              ownedUserLinkExists(agentphoneUserLinks),
            ),
            and(
              eq(chatAgentphoneContext.channel, "whatsapp"),
              ownedUserLinkExists(whatsappUserLinks),
            ),
          ),
        ),
      )
      .limit(1);
    return requiredAgentPhoneLaunchContext(row);
  });
}

export function agentphoneDeliveryFromContext(
  context: NonNullable<AgentPhoneThreadContext>,
) {
  return agentphoneDeliveryTargetSchema.parse({
    messageId: context.messageId,
    conversationId: context.conversationId,
    ...(context.isGroup ? { groupId: context.groupId } : {}),
    channel: context.channel,
    isGroup: context.isGroup,
    rootMessageId: context.rootMessageId,
    phoneHandle: context.phoneHandle,
    fromNumber: context.fromNumber,
    toNumber: context.toNumber,
    userLinkId: context.userLinkId,
    agentphoneAgentId: context.agentphoneAgentId,
  });
}

export function createAgentPhoneQueuedDelivery(args: IntegrationLaunchSource) {
  return createQueuedDelivery(
    createAgentPhoneLaunchContext(args),
    agentphoneDeliveryFromContext,
  );
}

export const loadAgentPhoneActivePrompt$ = command(
  async ({ get }, args: ActivePromptSource) => {
    const context = await get(createAgentPhoneLaunchContext(args));
    if (!context) {
      return null;
    }
    const appendSystemPrompt = agentphoneSystemPromptFromContext(
      context,
      args.featureSwitchContext,
    );
    // An invalid reply target still disqualifies a follow-up.
    agentphoneDeliveryFromContext(context);
    return { prompt: context.messageText, appendSystemPrompt };
  },
);

export function agentphoneSystemPromptFromContext(
  context: NonNullable<AgentPhoneThreadContext>,
  featureSwitchContext: FeatureSwitchContext,
) {
  return buildAgentPhonePrompt(
    {
      sharedNumber: optionalEnv("AGENTPHONE_PHONE_NUMBER") ?? "",
      phoneHandle: context.phoneHandle,
      conversationId: context.conversationId,
      groupId: context.groupId,
      channel: context.channel,
      isGroup: context.isGroup,
      messageId: context.messageId,
      agentphoneAgentId: context.agentphoneAgentId,
    },
    resolveIntegrationNotePrompt({
      triggerSource: "agentphone",
      agentPhoneChannel: context.channel,
      featureSwitchContext,
    }),
    context.threadContext,
  );
}
