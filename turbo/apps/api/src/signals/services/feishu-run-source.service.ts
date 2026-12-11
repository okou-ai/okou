import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatFeishuContext } from "@okouai/db/schema/chat-feishu-context";
import { feishuChatThreadRoutes } from "@okouai/db/schema/feishu-chat-thread-route";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { and, eq, isNotNull, notExists } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { computed } from "ccstate";
import { db$ } from "../external/db";
import { feishuAccountOwnerCondition } from "./feishu-account-owner";

const revokedInputs = alias(chatEvents, "feishu_source_revoked_inputs");

/** A shared installation grants authority only for this Run's consumed input. */
export function feishuRunSource(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly runId?: string;
  readonly platform?: FeishuPlatform;
  readonly installationId?: string;
  readonly chat?: string;
  readonly user?: string;
}) {
  return computed(async (get) => {
    if (!args.runId) {
      return undefined;
    }
    const sources = await get(db$)
      .selectDistinct({
        id: feishuOrgInstallations.id,
        chatId: chatFeishuContext.chatId,
        chatType: chatFeishuContext.chatType,
        senderOpenId: chatFeishuContext.senderOpenId,
      })
      .from(activeAgentRuns)
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.runId, activeAgentRuns.runId),
          eq(chatEvents.chatThreadId, activeAgentRuns.chatThreadId),
          eq(chatEvents.eventType, "input.prompt"),
          eq(chatEvents.contextType, "feishu"),
        ),
      )
      .innerJoin(
        chatFeishuContext,
        and(
          eq(chatFeishuContext.id, chatEvents.contextId),
          eq(chatFeishuContext.chatThreadId, chatEvents.chatThreadId),
        ),
      )
      .innerJoin(
        feishuChatThreadRoutes,
        and(
          eq(feishuChatThreadRoutes.chatThreadId, chatEvents.chatThreadId),
          eq(
            feishuChatThreadRoutes.connectionId,
            chatFeishuContext.connectionId,
          ),
          eq(feishuChatThreadRoutes.chatId, chatFeishuContext.chatId),
          eq(feishuChatThreadRoutes.userId, args.userId),
        ),
      )
      .innerJoin(
        feishuOrgConnections,
        and(
          eq(feishuOrgConnections.id, feishuChatThreadRoutes.connectionId),
          eq(
            feishuOrgConnections.installationId,
            chatFeishuContext.installationId,
          ),
          eq(feishuOrgConnections.feishuOpenId, chatFeishuContext.senderOpenId),
        ),
      )
      .innerJoin(
        feishuOrgInstallations,
        eq(feishuOrgInstallations.id, chatFeishuContext.installationId),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.userId, args.userId),
          eq(activeAgentRuns.orgId, args.orgId),
          feishuAccountOwnerCondition(args),
          isNotNull(feishuOrgInstallations.setupCompletedAt),
          isNotNull(feishuOrgConnections.connectorId),
          args.platform
            ? eq(feishuOrgInstallations.platform, args.platform)
            : undefined,
          args.installationId
            ? eq(feishuOrgInstallations.id, args.installationId)
            : undefined,
          args.chat ? eq(chatFeishuContext.chatId, args.chat) : undefined,
          notExists(
            get(db$)
              .select({ id: revokedInputs.id })
              .from(revokedInputs)
              .where(eq(revokedInputs.revokesEventId, chatEvents.id)),
          ),
        ),
      )
      .limit(2);
    const source = sources[0];
    if (!source || sources.length !== 1) {
      return undefined;
    }
    if (
      args.user &&
      (source.chatType !== "p2p" ||
        (args.user !== "me" && args.user !== source.senderOpenId))
    ) {
      return undefined;
    }
    return source;
  });
}
