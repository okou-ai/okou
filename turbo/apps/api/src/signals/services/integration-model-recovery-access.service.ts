import { command } from "ccstate";
import { and, eq, or } from "drizzle-orm";
import { uuid } from "zod";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { slackChatThreadRoutes } from "@okouai/db/schema/slack-chat-thread-route";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { discordChatThreadRoutes } from "@okouai/db/schema/discord-chat-thread-route";
import { discordOrgConnections } from "@okouai/db/schema/discord-org-connection";
import { feishuChatThreadRoutes } from "@okouai/db/schema/feishu-chat-thread-route";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { teamsChatThreadRoutes } from "@okouai/db/schema/teams-chat-thread-route";
import { teamsOrgConnections } from "@okouai/db/schema/teams-org-connection";
import { telegramChatThreadRoutes } from "@okouai/db/schema/telegram-chat-thread-route";
import { telegramOfficialUserLinks } from "@okouai/db/schema/telegram-official-user-link";
import { type ReadonlyDb, db$ } from "../external/db";

export type RecoveryActor = {
  readonly eventId: string;
  readonly platformUserId: string;
  readonly conversationId: string;
} & (
  | { readonly channel: "slack"; readonly workspaceId: string }
  | {
      readonly channel: "teams";
      readonly workspaceId: string;
      readonly aadObjectId?: string;
    }
  | { readonly channel: "discord" }
  | { readonly channel: "telegram" }
  | { readonly channel: "feishu"; readonly installationId: string }
);

const RECOVERY_IDENTITY_COLUMNS = {
  eventId: chatEvents.id,
  orgId: chatThreads.orgId,
  userId: chatThreads.userId,
} as const;

function baseRecoveryQuery(db: ReadonlyDb) {
  return db
    .select(RECOVERY_IDENTITY_COLUMNS)
    .from(chatEvents)
    .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId));
}

function queryMessagingRecoveryIdentity(
  db: ReadonlyDb,
  actor: Extract<
    RecoveryActor,
    { readonly channel: "slack" | "discord" | "feishu" }
  >,
) {
  const base = baseRecoveryQuery(db);
  if (actor.channel === "slack") {
    return base
      .innerJoin(
        slackChatThreadRoutes,
        and(
          eq(slackChatThreadRoutes.chatThreadId, chatThreads.id),
          eq(slackChatThreadRoutes.userId, chatThreads.userId),
          eq(slackChatThreadRoutes.channelId, actor.conversationId),
        ),
      )
      .innerJoin(
        slackOrgConnections,
        and(
          eq(slackOrgConnections.id, slackChatThreadRoutes.connectionId),
          eq(slackOrgConnections.userId, chatThreads.userId),
          eq(slackOrgConnections.slackUserId, actor.platformUserId),
          eq(slackOrgConnections.slackWorkspaceId, actor.workspaceId),
        ),
      )
      .where(eq(chatEvents.id, actor.eventId))
      .limit(1);
  }
  if (actor.channel === "discord") {
    return base
      .innerJoin(
        discordChatThreadRoutes,
        and(
          eq(discordChatThreadRoutes.chatThreadId, chatThreads.id),
          eq(discordChatThreadRoutes.userId, chatThreads.userId),
          or(
            eq(
              discordChatThreadRoutes.destinationChannelId,
              actor.conversationId,
            ),
            eq(discordChatThreadRoutes.channelId, actor.conversationId),
          ),
        ),
      )
      .innerJoin(
        discordOrgConnections,
        and(
          eq(discordOrgConnections.id, discordChatThreadRoutes.connectionId),
          eq(discordOrgConnections.userId, chatThreads.userId),
          eq(discordOrgConnections.orgId, chatThreads.orgId),
          eq(discordOrgConnections.discordUserId, actor.platformUserId),
        ),
      )
      .where(eq(chatEvents.id, actor.eventId))
      .limit(1);
  }
  return base
    .innerJoin(
      feishuChatThreadRoutes,
      and(
        eq(feishuChatThreadRoutes.chatThreadId, chatThreads.id),
        eq(feishuChatThreadRoutes.userId, chatThreads.userId),
        eq(feishuChatThreadRoutes.chatId, actor.conversationId),
      ),
    )
    .innerJoin(
      feishuOrgConnections,
      and(
        eq(feishuOrgConnections.id, feishuChatThreadRoutes.connectionId),
        eq(feishuOrgConnections.userId, chatThreads.userId),
        eq(feishuOrgConnections.orgId, chatThreads.orgId),
        eq(feishuOrgConnections.installationId, actor.installationId),
        eq(feishuOrgConnections.feishuOpenId, actor.platformUserId),
      ),
    )
    .where(eq(chatEvents.id, actor.eventId))
    .limit(1);
}

function queryTeamsOrTelegramRecoveryIdentity(
  db: ReadonlyDb,
  actor: Extract<RecoveryActor, { readonly channel: "teams" | "telegram" }>,
) {
  const base = baseRecoveryQuery(db);
  if (actor.channel === "teams") {
    return base
      .innerJoin(
        teamsChatThreadRoutes,
        and(
          eq(teamsChatThreadRoutes.chatThreadId, chatThreads.id),
          eq(teamsChatThreadRoutes.userId, chatThreads.userId),
          eq(teamsChatThreadRoutes.conversationId, actor.conversationId),
        ),
      )
      .innerJoin(
        teamsOrgConnections,
        and(
          eq(teamsOrgConnections.id, teamsChatThreadRoutes.connectionId),
          eq(teamsOrgConnections.userId, chatThreads.userId),
          eq(teamsOrgConnections.orgId, chatThreads.orgId),
          eq(teamsOrgConnections.teamsTenantId, actor.workspaceId),
          or(
            eq(teamsOrgConnections.teamsUserId, actor.platformUserId),
            actor.aadObjectId
              ? eq(teamsOrgConnections.teamsAadObjectId, actor.aadObjectId)
              : undefined,
          ),
        ),
      )
      .where(eq(chatEvents.id, actor.eventId))
      .limit(1);
  }
  return base
    .innerJoin(
      telegramChatThreadRoutes,
      and(
        eq(telegramChatThreadRoutes.chatThreadId, chatThreads.id),
        eq(telegramChatThreadRoutes.chatId, actor.conversationId),
      ),
    )
    .innerJoin(
      telegramOfficialUserLinks,
      and(
        eq(
          telegramOfficialUserLinks.id,
          telegramChatThreadRoutes.telegramOfficialUserLinkId,
        ),
        eq(telegramOfficialUserLinks.userId, chatThreads.userId),
        eq(telegramOfficialUserLinks.orgId, chatThreads.orgId),
        eq(telegramOfficialUserLinks.telegramUserId, actor.platformUserId),
      ),
    )
    .where(eq(chatEvents.id, actor.eventId))
    .limit(1);
}

/** Called only after the integration's signature/authorization is verified. */
export const integrationModelRecoveryIdentity$ = command(
  async ({ get }, actor: RecoveryActor, signal: AbortSignal) => {
    if (!uuid().safeParse(actor.eventId).success) {
      return null;
    }
    const db = get(db$);
    const rows =
      actor.channel === "teams" || actor.channel === "telegram"
        ? await queryTeamsOrTelegramRecoveryIdentity(db, actor)
        : await queryMessagingRecoveryIdentity(db, actor);
    signal.throwIfAborted();
    return rows[0] ?? null;
  },
);
