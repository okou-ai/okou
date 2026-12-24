import { command } from "ccstate";
import { delay } from "signal-timers";
import { now } from "../../lib/time";
import {
  integrationsDiscordMessageContract,
  type SendDiscordMessageResponse,
} from "@okouai/api-contracts/contracts/integrations-discord-message";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { discordClient } from "../external/discord-client";
import {
  discordMessageUrl,
  splitDiscordMessage,
} from "../../lib/discord-message";
import type { DiscordConversationAccess } from "../services/discord-access.service";
import { readDiscordContextMessage$ } from "../services/discord-context.service";
import {
  discordApiFailure,
  type DiscordFailureResponse,
} from "../services/discord-api-response";
import {
  requireDiscordOutputAccess$,
  resolveDiscordOutputChannel$,
} from "../services/discord-output-destination.service";
import type { RouteEntry } from "../route-entry";
import { integrationMessageSendLabels$ } from "../services/integration-message-context.service";
import { discordMessageSendFooter } from "../services/integration-message-send-presentation.service";
import { appendIntegrationMessageFooter } from "../../lib/integration-message-footer";

function partialFailure(
  response: DiscordFailureResponse,
  deliveredMessages: SendDiscordMessageResponse["messages"],
) {
  return {
    ...response,
    body: { error: { ...response.body.error, deliveredMessages } },
  };
}

const sendChunk$ = command(
  async (
    { set },
    args: {
      orgId: string;
      userId: string;
      guildId?: string;
      channelId: string;
      content: string;
      initialAccess?: Extract<DiscordConversationAccess, { kind: "allowed" }>;
      replyToMessageId?: string;
    },
    signal: AbortSignal,
  ) => {
    const { initialAccess, ...target } = args;
    let retryDeadline: number | undefined;
    let retryFailure: DiscordFailureResponse | undefined;
    for (let attempt = 1; ; attempt += 1) {
      let access =
        attempt === 1 && initialAccess
          ? initialAccess
          : await set(
              requireDiscordOutputAccess$,
              { ...target, createThread: true, allowOtherDmRecipients: true },
              signal,
            );
      if (access.kind === "denied") {
        return access;
      }
      if (
        retryDeadline !== undefined &&
        now() >= retryDeadline &&
        retryFailure
      ) {
        return { kind: "denied" as const, response: retryFailure };
      }
      if (args.replyToMessageId && access.channel.type !== 1) {
        const referenced = await set(
          readDiscordContextMessage$,
          { ...target, messageId: args.replyToMessageId },
          signal,
        );
        if (referenced.kind === "denied") {
          return referenced;
        }
        // Reference reads may outlive a permission or binding change.
        access = await set(
          requireDiscordOutputAccess$,
          { ...target, createThread: true, allowOtherDmRecipients: true },
          signal,
        );
        if (access.kind === "denied") {
          return access;
        }
      }
      // Never read bot DM content. Discord validates DM references on send.
      const sent = await discordClient.createDiscordMessage(
        {
          botToken: access.botToken,
          channelId: args.channelId,
          content: args.content,
          replyToMessageId: args.replyToMessageId,
        },
        signal,
      );
      if (sent.kind === "ok") {
        if (sent.data.channel_id !== args.channelId) {
          throw new Error(
            "Discord sent message response has another channel identity",
          );
        }
        return {
          kind: "delivered" as const,
          message: {
            id: sent.data.id,
            channelId: sent.data.channel_id,
            url: discordMessageUrl({
              guildId: access.channel.guild_id,
              channelId: sent.data.channel_id,
              messageId: sent.data.id,
            }),
          },
        };
      }
      const response = discordApiFailure(sent);
      if (
        sent.kind !== "discord-error" ||
        sent.status !== 429 ||
        sent.retryAfterMs === undefined
      ) {
        return { kind: "denied" as const, response };
      }
      retryDeadline ??= now() + 10_000;
      if (attempt >= 3 || sent.retryAfterMs >= retryDeadline - now()) {
        return { kind: "denied" as const, response };
      }
      retryFailure = response;
      await delay(sent.retryAfterMs, { signal });
      signal.throwIfAborted();
    }
  },
);

const sendMessage$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const body = await get(
    bodyResultOf(integrationsDiscordMessageContract.sendMessage),
  );
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const destination = await set(
    resolveDiscordOutputChannel$,
    {
      ...auth,
      guildId: body.data.guildId,
      channelId: body.data.channelId,
      recipientId: body.data.userId,
    },
    signal,
  );
  if (destination.kind === "denied") {
    return partialFailure(destination.response, []);
  }
  const labels = await get(integrationMessageSendLabels$);
  signal.throwIfAborted();
  // Identify the actual DM peer before splitting the text. Reuse this
  // check only for the first attempt of the first chunk.
  const firstAccess = await set(
    requireDiscordOutputAccess$,
    {
      ...auth,
      guildId: body.data.guildId,
      channelId: destination.channelId,
      createThread: true,
      allowOtherDmRecipients: true,
    },
    signal,
  );
  if (firstAccess.kind === "denied") {
    return partialFailure(firstAccess.response, []);
  }
  const footer = discordMessageSendFooter(firstAccess, labels);
  const text = appendIntegrationMessageFooter(body.data.text, footer);
  const messages: SendDiscordMessageResponse["messages"] = [];
  for (const content of splitDiscordMessage(text)) {
    const result = await set(
      sendChunk$,
      {
        ...auth,
        guildId: body.data.guildId,
        channelId: destination.channelId,
        content,
        initialAccess: messages.length === 0 ? firstAccess : undefined,
        ...(messages.length === 0 && body.data.replyToMessageId !== undefined
          ? { replyToMessageId: body.data.replyToMessageId }
          : {}),
      },
      signal,
    );
    if (result.kind === "denied") {
      return partialFailure(result.response, messages);
    }
    messages.push(result.message);
  }
  return { status: 200 as const, body: { messages } };
});

export const integrationsDiscordMessageRoutes: readonly RouteEntry[] = [
  {
    route: integrationsDiscordMessageContract.sendMessage,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        agentAccess: true,
      },
      sendMessage$,
    ),
  },
];
