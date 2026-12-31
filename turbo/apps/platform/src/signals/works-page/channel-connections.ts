import { command } from "ccstate";
import { setAgentPhoneConnectDialogOpen$ } from "../okou-page/agentphone.ts";
import { watchDiscordConnection$ } from "../okou-page/discord.ts";
import {
  setEmailConnectDialogOpen$,
  watchEmailConnection$,
} from "../okou-page/email.ts";
import { watchGithubIntegration$ } from "../okou-page/github.ts";
import { watchSlackConnection$ } from "../okou-page/slack.ts";
import { watchTeamsConnection$ } from "../okou-page/teams.ts";
import {
  reloadTelegramBots$,
  watchTelegramConnection$,
} from "../okou-page/telegram.ts";
import { initWechat$, wechatStatus$ } from "../okou-page/wechat.ts";
import { watchWhatsappConnection$ } from "../okou-page/whatsapp.ts";
import { reloadFeishuChannelStatus$ } from "./feishu-channel-status.ts";

/** Start a visit to the channel cards, on their page or in Settings. */
export const refreshChannels$ = command(({ set }) => {
  set(setAgentPhoneConnectDialogOpen$, false);
  set(setEmailConnectDialogOpen$, false);
  set(reloadTelegramBots$);
  set(reloadFeishuChannelStatus$);
  set(initWechat$);
});

/** Keep the cards current until the page or the Settings section closes. */
export const watchChannels$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    await Promise.all([
      set(watchSlackConnection$, signal),
      set(watchTeamsConnection$, signal),
      set(watchDiscordConnection$, signal),
      get(wechatStatus$),
      set(watchGithubIntegration$, signal),
      set(watchTelegramConnection$, signal),
      set(watchWhatsappConnection$, signal),
      set(watchEmailConnection$, signal),
    ]);
    signal.throwIfAborted();
  },
);
