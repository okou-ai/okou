import { command } from "ccstate";
import { and, eq, isNull, notExists, or } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatSlackContext } from "@okouai/db/schema/chat-slack-context";
import { slackChatThreadRoutes } from "@okouai/db/schema/slack-chat-thread-route";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";

import { notFound } from "../../lib/error";
import { db$ } from "../external/db";
import { createSlackClient } from "../external/slack-message-client";
import { decryptPersistentSecretValue } from "./crypto.utils";

const revokedInputs = alias(chatEvents, "slack_source_revoked_inputs");

const sourceChannel$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
      readonly channel?: string;
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const sources = await db
      .selectDistinct({
        installation: slackOrgInstallations,
        slackUserId: slackOrgConnections.slackUserId,
        identityWorkspaceId: slackOrgConnections.slackWorkspaceId,
        senderUserId: chatSlackContext.senderUserId,
        channelId: chatSlackContext.channelId,
      })
      .from(activeAgentRuns)
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.runId, activeAgentRuns.runId),
          eq(chatEvents.chatThreadId, activeAgentRuns.chatThreadId),
          eq(chatEvents.eventType, "input.prompt"),
          eq(chatEvents.contextType, "slack"),
        ),
      )
      .innerJoin(
        chatSlackContext,
        and(
          eq(chatSlackContext.id, chatEvents.contextId),
          eq(chatSlackContext.chatThreadId, chatEvents.chatThreadId),
        ),
      )
      .innerJoin(
        slackChatThreadRoutes,
        and(
          eq(slackChatThreadRoutes.chatThreadId, chatEvents.chatThreadId),
          eq(slackChatThreadRoutes.userId, args.userId),
          eq(slackChatThreadRoutes.channelId, chatSlackContext.channelId),
          or(
            eq(slackChatThreadRoutes.threadTs, chatSlackContext.routeThreadTs),
            and(
              isNull(chatSlackContext.routeThreadTs),
              eq(slackChatThreadRoutes.threadTs, chatSlackContext.threadTs),
            ),
          ),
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
            chatSlackContext.workspaceId,
          ),
          eq(slackOrgInstallations.botUserId, chatSlackContext.botUserId),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.userId, args.userId),
          eq(activeAgentRuns.orgId, args.orgId),
          args.channel
            ? eq(chatSlackContext.channelId, args.channel)
            : undefined,
          notExists(
            db
              .select({ id: revokedInputs.id })
              .from(revokedInputs)
              .where(eq(revokedInputs.revokesEventId, chatEvents.id)),
          ),
        ),
      )
      .limit(2);
    signal.throwIfAborted();
    return sources.length === 1 ? sources[0] : undefined;
  },
);

/** Resolve only this Run's consumed conversation and verified input sender. */
export const resolveSlackRunSource$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId?: string;
      readonly channel?: string;
      readonly foreignOnly?: boolean;
    },
    signal: AbortSignal,
  ) => {
    if (!args.runId) {
      return undefined;
    }
    const source = await set(
      sourceChannel$,
      { ...args, runId: args.runId },
      signal,
    );
    if (
      !source?.channelId ||
      (args.foreignOnly && source.installation.orgId === args.orgId)
    ) {
      return undefined;
    }
    const botToken = await decryptPersistentSecretValue(
      source.installation.encryptedBotToken,
      source.installation.orgId ? { orgId: source.installation.orgId } : {},
    );
    signal.throwIfAborted();
    const client = createSlackClient(botToken, { automaticRetries: false });
    const identity = source.senderUserId
      ? await client.fetchUserIdentity(source.senderUserId)
      : undefined;
    signal.throwIfAborted();
    if (
      !identity ||
      identity.id !== source.slackUserId ||
      identity.teamId !== source.identityWorkspaceId ||
      identity.deleted ||
      identity.isBot
    ) {
      return notFound(
        "The Slack input sender no longer matches your connected account",
      );
    }
    return { ...source, channelId: source.channelId, botToken, client };
  },
);
