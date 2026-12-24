import { feishuAccountOwnerCondition } from "./feishu-account-owner";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { teamsChatThreadRoutes } from "@okouai/db/schema/teams-chat-thread-route";
import { teamsOrgConnections } from "@okouai/db/runtime/teams-org-connection";
import { teamsOrgInstallations } from "@okouai/db/schema/teams-org-installation";

import { db$ } from "../external/db";
import type { TeamsMentionEntity } from "../external/teams-bot-client";
import { INTEGRATION_DM_SESSION_KEY } from "../../lib/integration-dm-session";
import { escapeHtml } from "../../lib/telegram-format";
import { escapeMarkdownFooterLabel } from "../../lib/integration-message-footer";
import type { DiscordConversationAccess } from "./discord-access.service";
import { teamsAccountOwnerCondition } from "./teams-workspace-identity.service";
import {
  integrationMessageSendLabels$,
  integrationMessageSendUserLabel$,
  integrationMessageSendFooterText,
} from "./integration-message-context.service";

export function discordMessageSendFooter(
  access: Extract<DiscordConversationAccess, { kind: "allowed" }>,
  labels: Awaited<ReturnType<typeof integrationMessageSendLabels$.read>>,
) {
  const { channel, binding } = access;
  const isSelfDm =
    channel.type === 1 && channel.recipients?.[0]?.id === binding.discordUserId;
  const footer = integrationMessageSendFooterText({
    agentLabel: escapeMarkdownFooterLabel(labels.agentLabel),
    userLabel:
      labels.runOwner && !isSelfDm ? `<@${binding.discordUserId}>` : undefined,
  });
  return footer ? `-# ${footer}` : undefined;
}

export const resolveFeishuMessageSendFooter$ = command(
  async (
    { get },
    args: {
      readonly installationId: string;
      readonly format: "text" | "card";
      readonly isSelfDm: boolean;
    },
    signal: AbortSignal,
  ) => {
    if (args.isSelfDm) {
      return undefined;
    }
    const labels = await get(integrationMessageSendLabels$);
    signal.throwIfAborted();
    if (!labels.runOwner) {
      return undefined;
    }
    const [sender] = await get(db$)
      .select({
        openId: feishuOrgConnections.feishuOpenId,
        name: feishuOrgConnections.feishuUserName,
      })
      .from(feishuOrgConnections)
      .innerJoin(
        feishuOrgInstallations,
        eq(feishuOrgInstallations.id, feishuOrgConnections.installationId),
      )
      .where(
        and(
          eq(feishuOrgConnections.installationId, args.installationId),
          eq(feishuOrgConnections.userId, labels.runOwner.userId),
          feishuAccountOwnerCondition(labels.runOwner),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    const name =
      sender?.name?.trim().replace(/\s+/gu, " ") ||
      (await get(integrationMessageSendUserLabel$));
    signal.throwIfAborted();
    const mention = sender
      ? args.format === "card"
        ? `<at id=${escapeHtml(sender.openId)}></at>`
        : `<at user_id="${escapeHtml(sender.openId)}">${name ? escapeHtml(name) : ""}</at>`
      : name
        ? escapeHtml(name)
        : undefined;
    return integrationMessageSendFooterText({
      agentLabel:
        args.format === "card"
          ? escapeMarkdownFooterLabel(labels.agentLabel)
          : labels.agentLabel
            ? escapeHtml(labels.agentLabel)
            : undefined,
      userLabel: mention,
    });
  },
);

export const resolveTeamsMessageSendPresentation$ = command(
  async (
    { get },
    target: {
      readonly installation: { readonly teamsTenantId: string };
      readonly recipientId?: string;
      readonly conversationId: string;
    },
    signal: AbortSignal,
  ) => {
    const labels = await get(integrationMessageSendLabels$);
    signal.throwIfAborted();
    const entities: TeamsMentionEntity[] = [];
    if (!labels.runOwner) {
      return { footerText: undefined, entities };
    }
    const rows = await get(db$)
      .select({
        id: teamsOrgConnections.teamsAadObjectId,
        botUserId: teamsOrgConnections.teamsUserId,
        name: teamsOrgConnections.teamsUserDisplayName,
        dmRouteId: teamsChatThreadRoutes.id,
      })
      .from(teamsOrgConnections)
      .leftJoin(
        teamsChatThreadRoutes,
        and(
          eq(teamsChatThreadRoutes.connectionId, teamsOrgConnections.id),
          eq(teamsChatThreadRoutes.userId, labels.runOwner.userId),
          eq(teamsChatThreadRoutes.conversationId, target.conversationId),
          eq(teamsChatThreadRoutes.threadId, INTEGRATION_DM_SESSION_KEY),
        ),
      )
      .leftJoin(
        teamsOrgInstallations,
        eq(
          teamsOrgInstallations.teamsTenantId,
          teamsOrgConnections.teamsTenantId,
        ),
      )
      .where(
        and(
          teamsAccountOwnerCondition(labels.runOwner),
          eq(
            teamsOrgConnections.teamsTenantId,
            target.installation.teamsTenantId,
          ),
        ),
      )
      .limit(2);
    signal.throwIfAborted();
    const sender = rows.length === 1 ? rows[0] : undefined;
    if (
      sender &&
      (target.recipientId
        ? target.recipientId === sender.botUserId ||
          target.recipientId === sender.id
        : sender.dmRouteId)
    ) {
      return { footerText: undefined, entities };
    }
    const id = sender?.id ?? sender?.botUserId;
    const name =
      sender?.name?.trim().replace(/\s+/gu, " ") ||
      (await get(integrationMessageSendUserLabel$));
    signal.throwIfAborted();
    const mention = id && name ? `<at>${escapeHtml(name)}</at>` : undefined;
    if (id && name && mention) {
      entities.push({
        type: "mention",
        text: mention,
        mentioned: { id, name },
      });
    }
    return {
      footerText: integrationMessageSendFooterText({
        ...labels,
        agentLabel: escapeMarkdownFooterLabel(labels.agentLabel),
        userLabel: mention ?? escapeMarkdownFooterLabel(name),
      }),
      entities,
    };
  },
);
