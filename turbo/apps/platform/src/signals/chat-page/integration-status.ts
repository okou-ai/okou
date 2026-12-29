import { command } from "ccstate";
import { OFFICIAL_TELEGRAM_BOT_ID } from "@okouai/api-contracts/validators/integrations-telegram";
import type { IntegrationChannel } from "@okouai/core/integration-routes";
import {
  agentPhoneLinkStatus$,
  reloadAgentPhoneLinkStatus$,
} from "../okou-page/agentphone.ts";
import { discordOrgData$, refreshDiscordOrg$ } from "../okou-page/discord.ts";
import {
  emailLinkStatus$,
  reloadEmailLinkStatus$,
} from "../okou-page/email.ts";
import {
  githubIntegrationData$,
  reloadGithubIntegration$,
} from "../okou-page/github.ts";
import { slackOrgData$, reloadSlackOrg$ } from "../okou-page/slack.ts";
import { readTeamsStatus$ } from "../okou-page/teams.ts";
import { telegramBots$, reloadTelegramBots$ } from "../okou-page/telegram.ts";
import { wechatStatus$, refreshWechat$ } from "../okou-page/wechat.ts";
import {
  whatsappLinkStatus$,
  reloadWhatsappLinkStatus$,
} from "../okou-page/whatsapp.ts";
import {
  reloadFeishuChannelStatus$,
  worksFeishuConnections,
} from "../works-page/feishu-channel-status.ts";

export function integrationTopics(channel: IntegrationChannel) {
  const topic =
    channel === "whatsapp"
      ? "agentphone:changed"
      : channel === "lark"
        ? "feishu:changed"
        : `${channel}:changed`;
  const member = { scope: "member", topic } as const;
  if (channel === "slack") {
    return [member, { scope: "org", topic }] as const;
  }
  if (channel === "email") {
    return [member, { scope: "member", topic: "connector:changed" }] as const;
  }
  return [member];
}

// One member notification can cover multiple products. Read the requested
// channel's own binding rather than treating the notification as proof.
export const refreshIntegrationStatus$ = command(
  async (
    { get, set },
    channel: IntegrationChannel,
    signal: AbortSignal,
  ): Promise<{ linked: boolean; linkAttemptId?: string }> => {
    switch (channel) {
      case "agentphone": {
        set(reloadAgentPhoneLinkStatus$);
        return await get(agentPhoneLinkStatus$);
      }
      case "whatsapp": {
        set(reloadWhatsappLinkStatus$);
        return await get(whatsappLinkStatus$);
      }
      case "slack": {
        set(reloadSlackOrg$);
        const data = await get(slackOrgData$);
        signal.throwIfAborted();
        return {
          linked:
            data.isConnected &&
            data.isInstalled !== false &&
            !data.scopeMismatch,
        };
      }
      case "discord": {
        await set(refreshDiscordOrg$, signal);
        signal.throwIfAborted();
        const status = await get(discordOrgData$);
        signal.throwIfAborted();
        return { linked: status.isConnected };
      }
      case "teams": {
        return { linked: (await set(readTeamsStatus$, signal)).isConnected };
      }
      case "telegram": {
        set(reloadTelegramBots$);
        return {
          linked: (await get(telegramBots$)).some((bot) => {
            return bot.id === OFFICIAL_TELEGRAM_BOT_ID && bot.isConnected;
          }),
        };
      }
      case "github": {
        set(reloadGithubIntegration$);
        return { linked: (await get(githubIntegrationData$)).isConnected };
      }
      case "email": {
        set(reloadEmailLinkStatus$);
        const status = await get(emailLinkStatus$);
        signal.throwIfAborted();
        return { linked: status.configured && status.emails.length > 0 };
      }
      case "wechat": {
        await set(refreshWechat$, signal);
        signal.throwIfAborted();
        const status = await get(wechatStatus$);
        signal.throwIfAborted();
        return { linked: status?.status === "active" };
      }
      case "feishu":
      case "lark": {
        set(reloadFeishuChannelStatus$);
        return { linked: await get(worksFeishuConnections[channel]) };
      }
    }
  },
);
