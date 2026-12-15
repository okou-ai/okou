import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";
import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";

import type {
  SlackAnyBlock,
  SlackKnownBlock,
  SlackView,
} from "../signals/external/slack-block-kit";
import { env } from "./env";
import {
  OFFICIAL_SLACK_APP_NAME,
  OFFICIAL_SLACK_PRIMARY_COMMAND,
  officialSlackBotMention,
} from "./slack-official-app";

type SlackBlocks = SlackAnyBlock[];

interface AppHomeOptions {
  readonly appUrl?: string;
  readonly isLinked: boolean;
  readonly isInstalled?: boolean;
  readonly userId?: string;
  readonly userEmail?: string;
  readonly loginUrl?: string;
  readonly botUserId: string;
  readonly subtitle?: string;
}

function appUrl(override?: string): string {
  return override ?? env("APP_URL");
}

function commandsMrkdwn(): string {
  const { assistantName } = BRAND_PRESENTATION;
  return `*Commands*\n\u2022 \`${OFFICIAL_SLACK_PRIMARY_COMMAND} help\` - Show available commands\n\u2022 \`${OFFICIAL_SLACK_PRIMARY_COMMAND} connect\` - Connect to ${assistantName}\n\u2022 \`${OFFICIAL_SLACK_PRIMARY_COMMAND} disconnect\` - Disconnect from ${assistantName}`;
}

function buildConnectButtonBlocks(
  text: string,
  loginUrl: string,
  actionId: string,
): SlackBlocks {
  return [
    { type: "section", text: { type: "mrkdwn", text } },
    {
      type: "actions",
      elements: [
        {
          type: "button",
          text: { type: "plain_text", text: "Connect" },
          url: loginUrl,
          action_id: actionId,
          style: "primary",
        },
      ],
    },
  ];
}

function buildWorkspaceSettingsBlock(baseAppUrl: string): SlackKnownBlock {
  return {
    type: "section",
    text: { type: "mrkdwn", text: "Manage your workspace connections." },
    accessory: {
      type: "button",
      text: { type: "plain_text", text: "Settings" },
      url: `${baseAppUrl}/works`,
      action_id: "home_environment_setup",
    },
  };
}

function buildAppHomeHeaderBlocks(subtitle?: string): SlackBlocks {
  const { assistantName } = BRAND_PRESENTATION;
  return [
    {
      type: "header",
      text: {
        type: "plain_text",
        text: `Welcome to ${assistantName}! :wave:`,
      },
    },
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text:
          subtitle ??
          "Chat with Okou in Slack through direct messages and mentions.",
      },
    },
    { type: "divider" },
  ];
}

function buildAppHomeNotInstalledBlocks(baseAppUrl: string): SlackBlocks {
  const { brandName } = BRAND_PRESENTATION;
  return [
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text: `:warning: *${OFFICIAL_SLACK_APP_NAME} is not installed for this workspace*\nAsk a workspace admin to install ${OFFICIAL_SLACK_APP_NAME} from the platform.`,
      },
    },
    {
      type: "actions",
      elements: [
        {
          type: "button",
          text: { type: "plain_text", text: `Open ${brandName} Settings` },
          url: `${baseAppUrl}${INTEGRATION_SETTINGS_PATHS.slack}`,
          action_id: "home_open_settings",
          style: "primary",
        },
      ],
    },
  ];
}

function buildAppHomeDisconnectedBlocks(loginUrl?: string): SlackBlocks {
  if (loginUrl) {
    return buildConnectButtonBlocks(
      ":x: *Account not connected*",
      loginUrl,
      "home_login_prompt",
    );
  }
  return [
    {
      type: "section",
      text: { type: "mrkdwn", text: ":x: *Account not connected*" },
    },
  ];
}

function buildAppHomeUsageBlocks(options: AppHomeOptions): SlackBlocks {
  const { assistantName } = BRAND_PRESENTATION;
  const botMention = officialSlackBotMention(options.botUserId);
  return [
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text: ":bulb: *Here are some things you can do:*",
      },
    },
    { type: "section", text: { type: "mrkdwn", text: commandsMrkdwn() } },
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text: `*Usage*\nSend a DM or mention ${botMention} in any channel to chat with Okou.`,
      },
    },
    { type: "divider" },
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text: `*Disconnect ${assistantName} Account*\nThis will remove your ${assistantName} account connection`,
      },
      accessory: {
        type: "button",
        text: { type: "plain_text", text: "Disconnect" },
        action_id: "home_disconnect",
        style: "danger",
        confirm: {
          title: {
            type: "plain_text",
            text: `Disconnect ${assistantName} Account`,
          },
          text: {
            type: "plain_text",
            text: `This will remove your ${assistantName} account connection`,
          },
          confirm: { type: "plain_text", text: "Disconnect" },
          deny: { type: "plain_text", text: "Cancel" },
        },
      },
    },
  ];
}

export function buildAppHomeView(options: AppHomeOptions): SlackView {
  const blocks = buildAppHomeHeaderBlocks(options.subtitle);
  const baseAppUrl = appUrl(options.appUrl);

  if (options.isInstalled === false) {
    return {
      type: "home",
      blocks: [...blocks, ...buildAppHomeNotInstalledBlocks(baseAppUrl)],
    };
  }

  if (!options.isLinked) {
    return {
      type: "home",
      blocks: [...blocks, ...buildAppHomeDisconnectedBlocks(options.loginUrl)],
    };
  }

  const { assistantName } = BRAND_PRESENTATION;
  return {
    type: "home",
    blocks: [
      ...blocks,
      {
        type: "section",
        text: {
          type: "mrkdwn",
          text: `:white_check_mark: *Connected to ${assistantName}*\nAccount: ${
            options.userEmail || options.userId
          }`,
        },
      },
      { type: "divider" },
      buildWorkspaceSettingsBlock(baseAppUrl),
      { type: "divider" },
      ...buildAppHomeUsageBlocks(options),
    ],
  };
}

export function buildWelcomeMessage(botUserId: string): SlackBlocks {
  return [
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text: `:wave: *Hi! I'm ${officialSlackBotMention(botUserId)}.*\n\nSend me a message or mention me in a channel to get started.`,
      },
    },
  ];
}

export function buildNotConnectedErrorMessage(): SlackBlocks {
  return [
    {
      type: "section",
      text: { type: "mrkdwn", text: ":x: *Error*\nYou are not connected." },
    },
  ];
}

export function buildLoginPromptMessage(loginUrl: string): SlackBlocks {
  return buildConnectButtonBlocks(
    `To use ${BRAND_PRESENTATION.assistantName} in Slack, please connect your account first.`,
    loginUrl,
    "login_prompt",
  );
}

export function buildHelpMessage(opts?: {
  readonly botUserId?: string;
}): SlackBlocks {
  const botMention = opts?.botUserId
    ? officialSlackBotMention(opts.botUserId)
    : undefined;
  return [
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text: botMention
          ? `*${botMention} Slack Bot Help*`
          : "*Slack Bot Help*",
      },
    },
    { type: "divider" },
    { type: "section", text: { type: "mrkdwn", text: commandsMrkdwn() } },
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text: botMention
          ? `*Usage*\n\u2022 ${botMention} <message> - Send a message to your agent`
          : "*Usage*\n\u2022 Send a DM to this bot or mention it in a channel to message your agent",
      },
    },
  ];
}

export function buildSuccessMessage(message: string): SlackBlocks {
  return [
    {
      type: "section",
      text: { type: "mrkdwn", text: `:white_check_mark: ${message}` },
    },
  ];
}

export function buildLoginMessage(loginUrl: string): SlackBlocks {
  return buildConnectButtonBlocks(
    `Please connect your account to use ${BRAND_PRESENTATION.assistantName} in this workspace.`,
    loginUrl,
    "login",
  );
}
