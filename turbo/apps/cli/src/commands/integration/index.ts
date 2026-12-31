import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { approvalOption } from "../../lib/approval";
import { requestChatAction } from "../../lib/api/domains/chat-actions";
import { Command } from "commander";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  INTEGRATION_CHANNELS,
  type IntegrationChannel,
} from "@okouai/core/integration-routes";
import { INTEGRATION_SWITCHES } from "@okouai/core/integration-switches";
import {
  getClientConfig,
  handleError,
} from "../../lib/api/core/client-factory";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  getOkouChatThreadId,
  getOkouCurrentIntegration,
} from "../../lib/okou-env";
import { resolveActionCallback } from "../connector/action-url";
import { printLinkInstruction } from "../shared/action-link-instruction";

const PHONE_ALIASES = ["sms", "imessage", "phone"];
const CHANNEL_USES: Record<IntegrationChannel, string> = {
  email: "Start a chat by sending or forwarding an email to Okou.",
  agentphone: `SMS alerts and iMessage chats (also accepts ${PHONE_ALIASES.join(", ")}).`,
  whatsapp: "Receive messages and files on your linked WhatsApp account.",
  slack: "Talk to Okou in channels, threads and direct messages.",
  discord: "Talk to Okou in server channels, threads and direct messages.",
  teams: "Message Okou in Microsoft Teams chats and channels.",
  telegram: "Message the Okou bot in chats and forum topics.",
  wechat: "Chat directly with Okou on WeChat.",
  feishu: "Exchange messages and files with the Feishu bot.",
  lark: "Exchange messages and files with the Lark bot.",
  github: "Mention Okou on issues and pull requests.",
};

const channelHelp = [
  "\nChannels:",
  ...INTEGRATION_CHANNELS.map((channel) => {
    return `  ${channel.padEnd(12)}${CHANNEL_USES[channel]}`;
  }),
  `\nWorkspace settings control access to ${Object.keys(INTEGRATION_SWITCHES).join(", ")}.`,
].join("\n");

function resolveChannel(name: string): IntegrationChannel {
  if (PHONE_ALIASES.includes(name)) {
    return "agentphone";
  }
  const channel = INTEGRATION_CHANNELS.find((candidate) => {
    return candidate === name;
  });
  if (!channel) {
    throw new Error("Unknown channel. See okou integration connect --help.");
  }
  return channel;
}

async function checkAvailability(channel: IntegrationChannel) {
  const key = INTEGRATION_SWITCHES[channel];
  if (!key) return;
  const client = initClient(featureSwitchesContract, await getClientConfig());
  const result = await client.enabled({});
  if (result.status !== 200) {
    handleError(result, "Unable to check integration availability.");
  }
  if (!result.body.enabled.includes(key)) {
    throw new Error(`${channel} is not enabled for this workspace.`);
  }
}

export function createIntegrationCommand(): Command {
  const connect = new Command("connect")
    .addOption(approvalOption("channel.connect"))
    .description(
      "Get a channel setup link. Web Chat renders it as a message card.",
    )
    .argument("<channel>", "Channel to connect (see below)")
    .option(
      "--callback-prompt <prompt>",
      "Next user message after connection (required in Web Chat, max 200 characters)",
    )
    .option("--json", "Print the link as JSON")
    .addHelpText(
      "after",
      `${channelHelp}

Examples:
  okou integration connect sms --callback-prompt "Continue setting up my text alerts."
  okou integration connect email --callback-prompt "Show me how to forward a thread to Okou."
  okou integration connect discord --callback-prompt "Continue setting up Discord replies."

Web Chat displays a phone QR code for SMS and iMessage. The user sends the
prefilled code from their device. Never include codes or secrets in chat.
Outside Web Chat, omit --callback-prompt to share a standalone setup link.
This command does not connect an account or send a message.`,
    )
    .action(
      withErrorHandler(
        async (
          name: string,
          options: {
            approval?: ApprovalPresentation;
            callbackPrompt?: string;
            json?: boolean;
          },
        ) => {
          const channel = resolveChannel(name);
          const web = getOkouCurrentIntegration() === "web";
          const threadId = web ? getOkouChatThreadId() : undefined;
          if (web && !threadId?.trim()) {
            throw new Error(
              "Web Chat connection cards require the current thread.",
            );
          }
          const callback = resolveActionCallback(options.callbackPrompt, () => {
            return threadId;
          });
          await checkAvailability(channel);
          const url = await requestChatAction(
            { actionType: "channel.connect", arguments: { channel } },
            callback?.prompt,
            options.approval,
          );
          if (options.json) {
            console.log(JSON.stringify({ channel, url, flow: "connect" }));
            return;
          }
          console.log(url);
          printLinkInstruction({ callback: web, ownLine: true });
        },
      ),
    );
  return new Command("integration")
    .description("Connect Okou messaging channels")
    .addHelpText("after", channelHelp)
    .addCommand(connect);
}
