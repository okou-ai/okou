import { command, computed } from "ccstate";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatSlackContext } from "@okouai/db/schema/chat-slack-context";
import { slackChatThreadRoutes } from "@okouai/db/schema/slack-chat-thread-route";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { and, eq, isNull, or, sql } from "drizzle-orm";
import { chatThreads } from "@okouai/db/runtime/chat-thread";

import {
  buildSlackSystemPrompt,
  canonicalSlackAgentPrompt,
  resolveUserMentions,
} from "../../lib/slack-webhook-context";
import type { SlackUserInfo } from "../external/slack-message-client";
import { db$ } from "../external/db";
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

const REQUIRED_SLACK_LAUNCH_FIELDS = [
  "channelId",
  "botUserId",
  "conversationContext",
  "messageText",
  "messageFiles",
  "messageAssets",
  "mentionDisplayNames",
  "channelType",
  "threadTs",
] as const;

type SlackLaunchContextRow = Pick<
  typeof chatSlackContext.$inferSelect,
  | "channelId"
  | "workspaceId"
  | "botUserId"
  | "conversationContext"
  | "messageText"
  | "messageFiles"
  | "messageAssets"
  | "mentionDisplayNames"
  | "senderDisplayName"
  | "senderUserId"
  | "channelType"
  | "threadTs"
  | "routeThreadTs"
>;

function requiredSlackLaunchContext(row: SlackLaunchContextRow | undefined) {
  return requireNonNullFields(row, REQUIRED_SLACK_LAUNCH_FIELDS);
}

export type SlackThreadContext = ReturnType<typeof requiredSlackLaunchContext>;

export function createSlackLaunchContext(args: IntegrationLaunchSource) {
  return computed(async (get): Promise<SlackThreadContext> => {
    const db = get(db$);
    const [row] = await db
      .select({
        channelId: chatSlackContext.channelId,
        workspaceId: chatSlackContext.workspaceId,
        botUserId: chatSlackContext.botUserId,
        conversationContext: chatSlackContext.conversationContext,
        messageText: chatSlackContext.messageText,
        messageFiles: chatSlackContext.messageFiles,
        messageAssets: chatSlackContext.messageAssets,
        mentionDisplayNames: chatSlackContext.mentionDisplayNames,
        senderDisplayName: chatSlackContext.senderDisplayName,
        senderUserId: chatSlackContext.senderUserId,
        channelType: chatSlackContext.channelType,
        threadTs: chatSlackContext.threadTs,
        routeThreadTs: chatSlackContext.routeThreadTs,
      })
      .from(chatEvents)
      .innerJoin(
        chatSlackContext,
        chatEventContextJoinCondition(
          chatSlackContext.id,
          chatSlackContext.chatThreadId,
        ),
      )
      .innerJoin(
        slackChatThreadRoutes,
        and(
          eq(slackChatThreadRoutes.chatThreadId, chatEvents.chatThreadId),
          eq(slackChatThreadRoutes.channelId, chatSlackContext.channelId),
          or(
            and(
              isNull(chatSlackContext.routeThreadTs),
              eq(slackChatThreadRoutes.threadTs, chatSlackContext.threadTs),
            ),
            eq(slackChatThreadRoutes.threadTs, chatSlackContext.routeThreadTs),
          ),
          eq(slackChatThreadRoutes.userId, args.userId),
        ),
      )
      .innerJoin(
        slackOrgConnections,
        and(
          eq(slackOrgConnections.id, slackChatThreadRoutes.connectionId),
          eq(slackOrgConnections.userId, args.userId),
        ),
      )
      .innerJoin(
        slackOrgInstallations,
        and(
          eq(
            slackOrgInstallations.slackWorkspaceId,
            sql`coalesce(${chatSlackContext.workspaceId}, ${slackOrgConnections.slackWorkspaceId})`,
          ),
        ),
      )
      .innerJoin(chatThreads, chatThreadOwnerJoinCondition(args))
      .where(chatEventLaunchWhere(args, "slack", chatSlackContext.id))
      .limit(1);
    return requiredSlackLaunchContext(row);
  });
}

function mentionUserInfoMap(
  mentionDisplayNames: Readonly<Record<string, string>>,
): Map<string, SlackUserInfo> {
  return new Map(
    Object.entries(mentionDisplayNames).map(([id, name]) => {
      return [id, { id, name }] as const;
    }),
  );
}

function slackDeliveryFromContext(context: NonNullable<SlackThreadContext>) {
  return {
    ...(context.workspaceId ? { workspaceId: context.workspaceId } : {}),
    channelId: context.channelId,
    threadTs: context.threadTs,
    ...(context.routeThreadTs ? { routeThreadTs: context.routeThreadTs } : {}),
  };
}

export function createSlackQueuedDelivery(args: IntegrationLaunchSource) {
  return createQueuedDelivery(
    createSlackLaunchContext(args),
    slackDeliveryFromContext,
  );
}

export const loadSlackActivePrompt$ = command(
  async ({ get }, args: ActivePromptSource) => {
    const context = await get(createSlackLaunchContext(args));
    const { featureSwitchContext } = args;
    return context
      ? slackPromptFromContext({ context, featureSwitchContext })
      : null;
  },
);

export function slackPromptFromContext({
  context,
  featureSwitchContext,
}: {
  readonly context: NonNullable<SlackThreadContext>;
  readonly featureSwitchContext: FeatureSwitchContext;
}) {
  const messagePrompt = resolveUserMentions(
    context.messageText,
    mentionUserInfoMap(context.mentionDisplayNames),
  );
  return {
    prompt: canonicalSlackAgentPrompt(
      messagePrompt,
      context.messageFiles,
      context.messageAssets,
    ),
    appendSystemPrompt: buildSlackSystemPrompt({
      botUserId: context.botUserId,
      channelId: context.channelId,
      channelType: context.channelType,
      threadTs: context.threadTs,
      integrationNote: resolveIntegrationNotePrompt({
        triggerSource: "slack",
        featureSwitchContext,
      }),
      executionContext: context.conversationContext,
    }),
  };
}
