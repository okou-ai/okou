import { Command } from "commander";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  INTEGRATION_CHANNELS,
  INTEGRATION_SETTINGS_PATHS,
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
import { getPlatformOrigin } from "../../lib/platform-url";
import { finalizeActionUrl } from "../connector/action-url";
import { printLinkInstruction } from "../shared/action-link-instruction";

function resolveChannel(name: string): IntegrationChannel {
  if (name === "sms" || name === "phone" || name === "imessage") {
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
    .description(
      "Get a channel setup link. Web Chat renders it as a message card.",
    )
    .argument(
      "<channel>",
      [...INTEGRATION_CHANNELS, "sms", "imessage", "phone"].join(", "),
    )
    .option(
      "--callback-prompt <prompt>",
      "Next user message after connection (required in Web Chat, max 200 characters)",
    )
    .option("--json", "Print the link as JSON")
    .addHelpText(
      "after",
      `
Examples:
  okou integration connect sms --callback-prompt "Continue setting up my text alerts."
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
          options: { callbackPrompt?: string; json?: boolean },
        ) => {
          const channel = resolveChannel(name);
          const web = getOkouCurrentIntegration() === "web";
          const threadId = web ? getOkouChatThreadId() : undefined;
          if (web && !threadId?.trim()) {
            throw new Error(
              "Web Chat connection cards require the current thread.",
            );
          }
          const url = finalizeActionUrl(
            new URL(
              INTEGRATION_SETTINGS_PATHS[channel],
              await getPlatformOrigin(),
            ),
            options.callbackPrompt,
            () => {
              return threadId;
            },
          );
          await checkAvailability(channel);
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
    .addCommand(connect);
}
