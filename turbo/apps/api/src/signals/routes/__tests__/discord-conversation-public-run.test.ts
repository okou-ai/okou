import { createHmac } from "node:crypto";
import {
  discordGatewayContract,
  discordGatewaySigningPayload,
  type DiscordGatewayEnvelope,
} from "@okouai/api-contracts/contracts/discord-gateway";
import { integrationsDiscordMessageContract } from "@okouai/api-contracts/contracts/integrations-discord-message";
import { integrationsDiscordReadContract } from "@okouai/api-contracts/contracts/integrations-discord-read";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { discordGatewayRoutes } from "../discord-gateway";
import { integrationsDiscordMessageRoutes } from "../integrations-discord-message";
import { integrationsDiscordReadRoutes } from "../integrations-discord-read";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { userPreferencesRoutes } from "../user-preferences";
import { createBddApi } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { createRouteMocks } from "./helpers/route-test";
import {
  executionEnvironment,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import {
  configureDiscordApp,
  createPublicDiscordBinding,
  mockDiscordApplication,
  mockDiscordMemberships,
  uniqueDiscordSnowflake,
} from "./helpers/discord";
import {
  discordChatThreads,
  discordMessageForTest,
  DISCORD_TEST_APPLICATION_ID,
  DISCORD_TEST_GATEWAY_SECRET,
  mockDiscordProvider,
  setupConnectedDiscordActor,
} from "./helpers/discord-fixture";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publicRunOwner } from "./helpers/public-run-owner";

const context = testContext();
const runs = createRunsApi(context);

async function discordInbox(options: { readonly skipCursor?: boolean } = {}) {
  const linked = await setupConnectedDiscordActor(context, options);
  const provider = mockDiscordProvider(linked);
  mockDiscordApplication(1 << 18);
  const owner = publicRunOwner(context, linked.actor, {
    restoreEnvironment: captureConnectorExternalState(context, [
      "DISCORD_APPLICATION_ID",
      "DISCORD_BOT_TOKEN",
      "DISCORD_GATEWAY_SECRET",
      "DISCORD_PUBLIC_KEY",
    ]),
  });
  const gateway = setupApp({ context, routes: discordGatewayRoutes })(
    discordGatewayContract,
  );
  function message(options: Parameters<typeof discordMessageForTest>[1]) {
    return discordMessageForTest(linked, options);
  }
  function signedDelivery(
    payload: ReturnType<typeof message>,
    eventId: string,
  ) {
    const body: DiscordGatewayEnvelope = {
      version: 1,
      applicationId: DISCORD_TEST_APPLICATION_ID,
      eventType: "MESSAGE_CREATE",
      eventId,
      payload,
    };
    const timestamp = Math.floor(now() / 1000).toString();
    const signature = createHmac("sha256", DISCORD_TEST_GATEWAY_SECRET)
      .update(discordGatewaySigningPayload(timestamp, JSON.stringify(body)))
      .digest("hex");
    return gateway.post({
      extraHeaders: {
        "x-discord-gateway-timestamp": timestamp,
        "x-discord-gateway-signature": signature,
      },
      body,
    });
  }
  function receive(
    payload: ReturnType<typeof message>,
    eventId = `MESSAGE_CREATE:${payload.id}`,
  ) {
    return owner.run(() => {
      return accept(signedDelivery(payload, eventId), [200]);
    });
  }
  function reject(payload: ReturnType<typeof message>, eventId: string) {
    return owner.run(() => {
      return accept(signedDelivery(payload, eventId), [400]);
    });
  }
  function nextExecution() {
    return owner.run(async () => {
      const execution = await runs.nextReceivedExecution(linked.runnerGroup);
      owner.rememberExecution(execution.runId, execution.sandboxToken);
      return execution;
    });
  }
  return { linked, provider, message, receive, reject, nextExecution };
}

type DiscordInbox = Awaited<ReturnType<typeof discordInbox>>;

async function activeDiscordGuild() {
  const inbox = await discordInbox();
  const channelId = inbox.provider.guildChannelId;
  const mention = inbox.message({
    channelId,
    content: `<@${inbox.linked.botUserId}> Review the release tasks`,
  });
  expect((await inbox.receive(mention)).body.outcome).toBe("accepted");
  const execution = await inbox.nextExecution();
  const headers = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  const write = setupApp({ context, routes: integrationsDiscordMessageRoutes })(
    integrationsDiscordMessageContract,
  );
  const read = setupApp({ context, routes: integrationsDiscordReadRoutes })(
    integrationsDiscordReadContract,
  );
  return { ...inbox, channelId, headers, write, read, execution };
}

async function completeDiscordRun(
  execution: Awaited<ReturnType<DiscordInbox["nextExecution"]>>,
) {
  await createWebhookCallbackApi(context).requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: 0,
      completion: {
        cliAgentType: "claude-code",
        cliAgentSessionId: `discord-context-${execution.runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
  await flushWaitUntilForTest();
}

function store(
  inbox: DiscordInbox,
  channelId: string,
  id: string,
  content: string,
) {
  const message = inbox.message({ channelId, id, content, guild: false });
  inbox.provider.messages.set(id, message);
  return message;
}

test(
  "discord-conversation-parity-002 presents ten prior channel messages with resolved mentions",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await discordInbox();
    const channelId = inbox.provider.guildChannelId;
    const firstSnowflake = BigInt(uniqueDiscordSnowflake());
    const referencedUser = uniqueDiscordSnowflake();
    for (const index of Array.from({ length: 14 }, (_, index) => {
      return index;
    })) {
      const id = String(firstSnowflake + BigInt(index));
      const entry = store(
        inbox,
        channelId,
        id,
        `Decision ${String(index).padStart(2, "0")}\nAsk <@${referencedUser}>`,
      );
      inbox.provider.messages.set(id, {
        ...entry,
        mentions: [
          {
            id: referencedUser,
            username: "reviewer",
            global_name: "Release Reviewer",
          },
        ],
      });
    }
    const mention = inbox.message({
      id: String(firstSnowflake + 12n),
      channelId,
      content: `<@${inbox.linked.botUserId}> Summarize the release decisions`,
    });
    expect((await inbox.receive(mention)).body.outcome).toBe("accepted");
    const execution = await inbox.nextExecution();
    expect(execution.prompt).toContain("Summarize the release decisions");
    const history = execution.appendSystemPrompt ?? "";
    expect(history.match(/Decision \d{2}/gu)).toStrictEqual(
      Array.from({ length: 10 }, (_, index) => {
        return `Decision ${String(index + 2).padStart(2, "0")}`;
      }),
    );
    expect(history).toContain("Decision 11\nAsk");
    expect(history).toContain("Release Reviewer");
    expect(history).toContain(referencedUser);
    expect(history).toContain(
      `- SENDER: {id: ${inbox.linked.discordUserId}, name: member}`,
    );
    expect(history.match(/- RELATIVE_INDEX: -\d+/gu)).toStrictEqual(
      Array.from({ length: 10 }, (_, index) => {
        return `- RELATIVE_INDEX: ${index - 10}`;
      }),
    );
    expect(history).not.toContain("# Discord Thread Context");
    expect(history).not.toContain("Summarize the release decisions");
    await completeDiscordRun(execution);
  },
);

test(
  "discord-conversation-parity-004 retains readable thread history when parent history is denied",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await discordInbox();
    const thread = inbox.provider.createThread(uniqueDiscordSnowflake());
    const unrelated = uniqueDiscordSnowflake();
    const firstSnowflake = BigInt(uniqueDiscordSnowflake());
    store(
      inbox,
      inbox.provider.guildChannelId,
      String(firstSnowflake),
      "Unavailable parent discussion",
    );
    store(
      inbox,
      thread.id,
      String(firstSnowflake + 1n),
      "Approved rollback checklist",
    );
    const foreign = store(
      inbox,
      unrelated,
      String(firstSnowflake + 2n),
      "Unrelated team draft",
    );
    inbox.provider.channels.set(unrelated, {
      id: unrelated,
      type: 0,
      guild_id: inbox.linked.guildId,
      name: "other-team",
      permission_overwrites: [],
    });
    server.use(
      http.get(
        `https://discord.com/api/v10/channels/${inbox.provider.guildChannelId}/messages`,
        () => {
          return HttpResponse.json(
            { message: "Missing Access", code: 50_001 },
            { status: 403 },
          );
        },
      ),
    );
    const mention = inbox.message({
      id: String(firstSnowflake + 3n),
      channelId: thread.id,
      content: `<@${inbox.linked.botUserId}> Summarize my thread`,
    });
    const referenced = {
      ...mention,
      message_reference: { channel_id: unrelated, message_id: foreign.id },
    };
    expect((await inbox.receive(referenced)).body.outcome).toBe("accepted");
    const execution = await inbox.nextExecution();
    expect(execution.appendSystemPrompt).toContain(
      "Approved rollback checklist",
    );
    expect(execution.appendSystemPrompt).not.toMatch(
      /Unavailable parent discussion|Unrelated team draft/u,
    );
    await completeDiscordRun(execution);
  },
);

test(
  "discord-conversation-parity-005 does not import another workspace's referenced content into a DM",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await discordInbox();
    const otherWorkspace = uniqueDiscordSnowflake();
    const otherChannel = uniqueDiscordSnowflake();
    inbox.provider.channels.set(otherChannel, {
      id: otherChannel,
      type: 0,
      guild_id: otherWorkspace,
      name: "private",
      permission_overwrites: [],
    });
    const foreign = store(
      inbox,
      otherChannel,
      uniqueDiscordSnowflake(),
      "Other workspace private notes",
    );
    const direct = inbox.message({
      channelId: inbox.provider.dmChannelId,
      content: "Summarize my own plan",
      guild: false,
    });
    const referenced = {
      ...direct,
      message_reference: { channel_id: otherChannel, message_id: foreign.id },
    };
    expect((await inbox.receive(referenced)).body.outcome).toBe("accepted");
    const execution = await inbox.nextExecution();
    expect(execution.prompt).toBe("Summarize my own plan");
    expect(execution.appendSystemPrompt).not.toContain(foreign.content);
    await completeDiscordRun(execution);
  },
);

test(
  "discord-conversation-parity-011 requires history permission for a reply and still allows ordinary writes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await activeDiscordGuild();
    const guildId = inbox.linked.guildId;
    const target = store(
      inbox,
      inbox.channelId,
      uniqueDiscordSnowflake(),
      "Previous decision",
    );
    // VIEW_CHANNEL + SEND_MESSAGES + SEND_MESSAGES_IN_THREADS, without READ_MESSAGE_HISTORY.
    inbox.provider.state.everyonePermissions = String(
      (1n << 10n) | (1n << 11n) | (1n << 38n),
    );
    await accept(
      inbox.read.history({
        headers: inbox.headers,
        query: { guildId, channelId: inbox.channelId },
      }),
      [404],
    );
    const denied = await accept(
      inbox.write.sendMessage({
        headers: inbox.headers,
        body: {
          guildId,
          channelId: inbox.channelId,
          text: "Rejected reference",
          replyToMessageId: target.id,
        },
      }),
      [404],
    );
    expect(denied.body.error.deliveredMessages).toStrictEqual([]);
    const permitted = await accept(
      inbox.write.sendMessage({
        headers: inbox.headers,
        body: {
          guildId,
          channelId: inbox.channelId,
          text: "New deployment announcement",
        },
      }),
      [200],
    );
    expect(permitted.body.messages).toStrictEqual([
      {
        id: expect.any(String),
        channelId: inbox.channelId,
        url: expect.any(String),
      },
    ]);
    expect(
      inbox.provider.sentMessages
        .filter(({ channel_id: channelId }) => {
          return channelId === inbox.channelId;
        })
        .map(({ content }) => {
          return content;
        }),
    ).toStrictEqual([expect.stringContaining("New deployment announcement")]);
    await completeDiscordRun(inbox.execution);
  },
);

async function completeInLockedThread(moderator: boolean) {
  const inbox = await discordInbox();
  const thread = inbox.provider.createThread(uniqueDiscordSnowflake());
  const mention = inbox.message({
    channelId: thread.id,
    content: `<@${inbox.linked.botUserId}> Collect the release risks`,
  });
  expect((await inbox.receive(mention)).body.outcome).toBe("accepted");
  const execution = await inbox.nextExecution();
  const metadata = thread.thread_metadata;
  if (!metadata) {
    throw new Error("Expected native thread metadata");
  }
  thread.thread_metadata = { ...metadata, archived: true, locked: true };
  inbox.provider.state.everyonePermissions = String(
    (1n << 10n) |
      (1n << 11n) |
      (1n << 16n) |
      (1n << 38n) |
      (moderator ? 1n << 34n : 0n),
  );
  const answer = "Release risk: the cache migration needs approval.";
  const callbacks = createWebhookCallbackApi(context);
  const headers = { authorization: `Bearer ${execution.sandboxToken}` };
  await callbacks.requestAgentEvents(
    {
      runId: execution.runId,
      events: [
        {
          type: "assistant",
          sequenceNumber: 1,
          message: { content: [{ type: "text", text: answer }] },
        },
      ],
    },
    headers,
    [200],
  );
  await callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: 0,
      lastEventSequence: 1,
      completion: {
        cliAgentType: "claude-code",
        cliAgentSessionId: `discord-native-${execution.runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    headers,
    [200],
  );
  await flushWaitUntilForTest();
  const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Missing thread ID in execution");
  }
  const { userId, orgId } = inbox.linked;
  createRouteMocks(context).clerk.session(userId, orgId, "org:admin");
  const events = await readProjectedChatEvents(context, {
    threadId,
    headers: { authorization: "Bearer clerk-session" },
  });
  expect(events).toContainEqual(
    expect.objectContaining({
      eventType: "run.completed",
      runId: execution.runId,
    }),
  );
  const replies = inbox.provider.sentMessages.filter(
    ({ channel_id: channelId }) => {
      return channelId === thread.id;
    },
  );
  return { replies, answer };
}

test(
  "internal-callbacks-discord-022 suppresses a reply to a locked thread for a member without Manage Threads",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { replies } = await completeInLockedThread(false);
    expect(replies).toHaveLength(0);
  },
);

test(
  "internal-callbacks-discord-023 delivers a reply to a locked thread for a moderator",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { replies, answer } = await completeInLockedThread(true);
    expect(replies).toHaveLength(1);
    expect(replies[0]?.content).toContain(answer);
  },
);

test(
  "discord-conversation-parity-001 preserves a starter, older quote, and attachment in bounded thread context",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await discordInbox();
    const base = BigInt(uniqueDiscordSnowflake());
    const parent = inbox.provider.guildChannelId;
    for (let index = 0; index < 12; index += 1) {
      store(
        inbox,
        parent,
        String(base + BigInt(index)),
        `Prior planning ${String(index).padStart(2, "0")}`,
      );
    }
    const thread = inbox.provider.createThread(String(base + 12n));
    store(inbox, parent, thread.id, "Release decision thread starter");
    const quote = store(
      inbox,
      thread.id,
      String(base + 13n),
      "The earlier checkpoint decision",
    );
    for (let index = 14; index < 116; index += 1) {
      store(
        inbox,
        thread.id,
        String(base + BigInt(index)),
        `Checkpoint ${index}\nSecond line of the update`,
      );
    }
    const fileId = uniqueDiscordSnowflake();
    const entry = store(inbox, thread.id, String(base + 116n), "");
    const attachmentUrl =
      "https://cdn.discordapp.com/attachments/private-checklist.pdf";
    inbox.provider.messages.set(entry.id, {
      ...entry,
      attachments: [
        {
          id: fileId,
          filename: "checklist.pdf",
          content_type: "application/pdf",
          size: 173,
          url: attachmentUrl,
          proxy_url: attachmentUrl,
        },
      ],
    });
    const prompt = "Summarize checkpoint approvals";
    const mention = inbox.message({
      id: String(base + 117n),
      channelId: thread.id,
      content: `<@${inbox.linked.botUserId}> ${prompt}`,
    });
    const referenced = {
      ...mention,
      message_reference: { channel_id: thread.id, message_id: quote.id },
    };
    expect((await inbox.receive(referenced)).body.outcome).toBe("accepted");
    const execution = await inbox.nextExecution();
    expect(execution.prompt).toContain(prompt);
    const [parentHistory, threadHistory] = (
      execution.appendSystemPrompt ?? ""
    ).split("# Discord Thread Context");
    expect(parentHistory).toContain("# Recent Channel Messages");
    expect(parentHistory?.match(/Prior planning \d{2}/gu)).toHaveLength(10);
    expect(threadHistory?.match(/- RELATIVE_INDEX: -\d+/gu)).toHaveLength(100);
    expect(threadHistory).toContain("Release decision thread starter");
    expect(threadHistory).toContain(
      "[Referenced by current message]\nThe earlier checkpoint decision",
    );
    expect(threadHistory).toContain(
      "Checkpoint 114\nSecond line of the update",
    );
    expect(threadHistory).toContain(
      "[Discord file] checklist.pdf (application/pdf)",
    );
    expect(threadHistory).toContain(`[ID] ${fileId}`);
    expect(threadHistory).toContain(`[Channel ID] ${thread.id}`);
    expect(threadHistory).toContain(`[Message ID] ${entry.id}`);
    expect(execution.appendSystemPrompt).not.toContain(attachmentUrl);
    expect(execution.appendSystemPrompt).not.toContain(prompt);
    await completeDiscordRun(execution);
  },
);

test(
  "discord-conversation-parity-006 appends the initiating member once to the native reply chunks",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await activeDiscordGuild();
    const text = "R".repeat(2300);
    const query = { guildId: inbox.linked.guildId, channelId: inbox.channelId };
    const sent = await accept(
      inbox.write.sendMessage({
        headers: inbox.headers,
        body: { ...query, text },
      }),
      [200],
    );
    const history = await accept(
      inbox.read.history({ headers: inbox.headers, query }),
      [200],
    );
    expect(sent.body.messages).toHaveLength(2);
    const chunks = sent.body.messages.map(({ id }) => {
      return history.body.messages.find((message) => {
        return message.id === id;
      })?.content;
    });
    expect(chunks.join("")).toBe(
      `${text}\n\n-# Triggered by <@${inbox.linked.discordUserId}>`,
    );
    await completeDiscordRun(inbox.execution);
  },
);

test("discord-conversation-parity-007 replies to the target only on the first of three native chunks", async () => {
  configureDiscordApp();
  mockDiscordApplication(1 << 18);
  const bdd = createBddApi(context);
  const owner = bdd.user({ orgRole: "org:admin" });
  if (!owner.orgId) {
    throw new Error("Expected an organization for the native Discord caller");
  }
  const actor = {
    orgId: owner.orgId,
    userId: owner.userId,
    orgRole: "org:admin" as const,
  };
  await bdd.provisionWorkspace(owner);
  mockDiscordMemberships(context, [actor]);
  const linked = await createPublicDiscordBinding(context, {
    ...actor,
    flow: "install",
  });
  const provider = mockDiscordProvider(linked);
  const channelId = provider.guildChannelId;
  const target = discordMessageForTest(linked, {
    channelId,
    content: "Original release proposal",
  });
  provider.messages.set(target.id, target);
  const write = setupApp({ context, routes: integrationsDiscordMessageRoutes })(
    integrationsDiscordMessageContract,
  );
  const read = setupApp({ context, routes: integrationsDiscordReadRoutes })(
    integrationsDiscordReadContract,
  );
  const headers = { authorization: "Bearer clerk-session" };
  const query = { guildId: linked.guildId, channelId };
  const text = "A".repeat(4001);
  const sent = await accept(
    write.sendMessage({
      headers,
      body: { ...query, text, replyToMessageId: target.id },
    }),
    [200],
  );
  expect(sent.body.messages).toHaveLength(3);
  const history = await accept(read.history({ headers, query }), [200]);
  const chunks = sent.body.messages.map(({ id }) => {
    return history.body.messages.find((message) => {
      return message.id === id;
    });
  });
  expect(
    chunks
      .map((message) => {
        return message?.content;
      })
      .join(""),
  ).toBe(text);
  expect(
    chunks.map((message) => {
      return message?.replyTo?.messageId;
    }),
  ).toStrictEqual([target.id, undefined, undefined]);
  expect(provider.sentMessages).toMatchObject(
    sent.body.messages.map(({ id }) => {
      return { id, allowed_mentions: { parse: [], replied_user: false } };
    }),
  );
});

test(
  "discord-gateway-identity-001 rejects a replay with a changed author and keeps the single original prompt",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await discordInbox();
    const prompt = `<@${inbox.linked.botUserId}> Summarize the incident review`;
    const mention = inbox.message({
      channelId: inbox.provider.guildChannelId,
      content: prompt,
    });
    const deliveries = await Promise.all([
      inbox.receive(mention, `MESSAGE_CREATE:${mention.id}:first`),
      inbox.receive(mention, `MESSAGE_CREATE:${mention.id}:second`),
    ]);
    const execution = await inbox.nextExecution();
    const chatThreadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!chatThreadId) {
      throw new Error("Expected the guild mention to open a Chat");
    }
    const threadId: string = chatThreadId;

    function readEvents() {
      createRouteMocks(context).clerk.session(
        inbox.linked.userId,
        inbox.linked.orgId,
        "org:admin",
      );
      return readProjectedChatEvents(context, {
        threadId,
        headers: { authorization: "Bearer clerk-session" },
      });
    }
    function livePrompts(events: Awaited<ReturnType<typeof readEvents>>) {
      const revoked = new Set(
        events.flatMap((event) => {
          return "revokesEventId" in event && event.revokesEventId
            ? [event.revokesEventId]
            : [];
        }),
      );
      return events.filter((event) => {
        return event.eventType === "input.prompt" && !revoked.has(event.id);
      });
    }
    const before = livePrompts(await readEvents());

    const changed = await inbox.reject(
      {
        ...mention,
        author: { ...mention.author, id: uniqueDiscordSnowflake() },
      },
      `MESSAGE_CREATE:${mention.id}:changed`,
    );
    const replayed = await inbox.receive(
      mention,
      `MESSAGE_CREATE:${mention.id}:replayed`,
    );
    const threads = await discordChatThreads(context, inbox.linked);
    const after = livePrompts(await readEvents());
    await completeDiscordRun(execution);

    expect(
      deliveries
        .map(({ body }) => {
          return body.outcome;
        })
        .sort(),
    ).toStrictEqual(["accepted", "duplicate"]);
    expect(changed.body).toMatchObject({
      error: { code: "BAD_REQUEST", message: "Message identity changed" },
    });
    expect(replayed.body.outcome).toBe("duplicate");
    expect(threads).toMatchObject([{ id: threadId }]);
    expect(after).toStrictEqual(before);
    expect(after).toMatchObject([
      { runId: execution.runId, eventType: "input.prompt" },
    ]);
    expect(JSON.stringify(after)).toContain("Summarize the incident review");
  },
);

async function browserDefaultInbox() {
  const inbox = await discordInbox();
  const preferences = setupApp({ context, routes: userPreferencesRoutes })(
    userPreferencesContract,
  );
  async function setBrowserDefault(enabled: boolean) {
    createRouteMocks(context).clerk.session(
      inbox.linked.userId,
      inbox.linked.orgId,
      "org:admin",
    );
    await accept(
      preferences.update({
        headers: { authorization: "Bearer clerk-session" },
        body: { cloudBrowserEnabledByDefault: enabled },
      }),
      [200],
    );
  }
  async function browserState(threadId: string) {
    const [threads, metadata] = await Promise.all([
      discordChatThreads(context, inbox.linked),
      createChatFilesBddApi(context).readThreadMetadata(
        inbox.linked.actor,
        threadId,
      ),
    ]);
    return {
      listed: threads.find(({ id }) => {
        return id === threadId;
      })?.cloudBrowserEnabled,
      metadata: metadata.cloudBrowserEnabled,
    };
  }
  await setBrowserDefault(true);
  return { ...inbox, setBrowserDefault, browserState };
}

test(
  "discord-ingress-007 (1/2) keeps a guild thread created with the browser enabled after the default is disabled",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await browserDefaultInbox();
    const mention = inbox.message({
      channelId: inbox.provider.guildChannelId,
      content: `<@${inbox.linked.botUserId}> Draft the launch notes`,
    });
    expect((await inbox.receive(mention)).body.outcome).toBe("accepted");
    const first = await inbox.nextExecution();
    const threadId = executionEnvironment(first).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected the guild mention to open a Chat");
    }
    await completeDiscordRun(first);
    await inbox.setBrowserDefault(false);

    const followUp = inbox.message({
      channelId: mention.id,
      content: `<@${inbox.linked.botUserId}> Add the rollout owners`,
    });
    expect((await inbox.receive(followUp)).body.outcome).toBe("accepted");
    const second = await inbox.nextExecution();
    const state = await inbox.browserState(threadId);
    await completeDiscordRun(second);

    expect(executionEnvironment(second).OKOU_CHAT_THREAD_ID).toBe(threadId);
    expect(state).toStrictEqual({ listed: true, metadata: true });
  },
);

test(
  "discord-ingress-007 (2/2) starts a new DM with the browser disabled after the default changes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await browserDefaultInbox();
    await inbox.setBrowserDefault(false);

    const direct = inbox.message({
      channelId: inbox.provider.dmChannelId,
      guild: false,
      content: "Summarize the open incidents",
    });
    expect((await inbox.receive(direct)).body.outcome).toBe("accepted");
    const execution = await inbox.nextExecution();
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected the DM to open a Chat");
    }
    const state = await inbox.browserState(threadId);
    await completeDiscordRun(execution);

    expect(state).toStrictEqual({ listed: false, metadata: false });
  },
);

async function modelDefaultInbox() {
  const inbox = await discordInbox();
  const preference = setupApp({ context, routes: userModelPreferenceRoutes })(
    userModelPreferenceContract,
  );
  async function setDefaultModel(selectedModel: string) {
    createRouteMocks(context).clerk.session(
      inbox.linked.userId,
      inbox.linked.orgId,
      "org:admin",
    );
    await accept(
      preference.update({
        headers: { authorization: "Bearer clerk-session" },
        body: { selectedModel, serviceTier: null },
      }),
      [200],
    );
  }
  async function finish(
    execution: Awaited<ReturnType<DiscordInbox["nextExecution"]>>,
    answer: string,
  ) {
    const headers = { authorization: `Bearer ${execution.sandboxToken}` };
    const callbacks = createWebhookCallbackApi(context);
    await callbacks.requestAgentEvents(
      {
        runId: execution.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 1,
            message: { content: [{ type: "text", text: answer }] },
          },
        ],
      },
      headers,
      [200],
    );
    await callbacks.requestAgentComplete(
      {
        runId: execution.runId,
        exitCode: 0,
        lastEventSequence: 1,
        completion: {
          cliAgentType: "claude-code",
          cliAgentSessionId: `discord-model-${execution.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      headers,
      [200],
    );
    await flushWaitUntilForTest();
  }
  return { ...inbox, setDefaultModel, finish };
}

function threadIdOf(
  execution: Awaited<ReturnType<DiscordInbox["nextExecution"]>>,
) {
  const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected the Discord input to open a Chat");
  }
  return threadId;
}

test(
  "discord-ingress-046 (1/2) keeps the guild thread model when a follow-up arrives after the default changes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await modelDefaultInbox();
    const mention = inbox.message({
      channelId: inbox.provider.guildChannelId,
      content: `<@${inbox.linked.botUserId}> Draft the release notes`,
    });
    expect((await inbox.receive(mention)).body.outcome).toBe("accepted");
    const first = await inbox.nextExecution();
    await inbox.finish(first, "The release notes draft is ready.");
    await inbox.setDefaultModel("claude-opus-5-5");

    const followUp = inbox.message({
      channelId: mention.id,
      content: `<@${inbox.linked.botUserId}> Add the migration steps`,
    });
    expect((await inbox.receive(followUp)).body.outcome).toBe("accepted");
    const second = await inbox.nextExecution();
    const [metadata, run] = await Promise.all([
      createChatFilesBddApi(context).readThreadMetadata(
        inbox.linked.actor,
        threadIdOf(first),
      ),
      runs.readRun(inbox.linked.actor, second.runId),
    ]);
    await completeDiscordRun(second);

    expect(threadIdOf(second)).toBe(threadIdOf(first));
    expect(metadata).toMatchObject({ selectedModel: "claude-fable-5-1" });
    expect(run).toMatchObject({ source: { model: "claude-fable-5-1" } });
    expect(second.prompt).toContain("Add the migration steps");
  },
);

test(
  "discord-ingress-046 (2/2) keeps a DM on its pinned Opus model without importing the earlier private reply",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await modelDefaultInbox();
    await inbox.setDefaultModel("claude-opus-5-5");
    const direct = (content: string) => {
      return inbox.message({
        channelId: inbox.provider.dmChannelId,
        guild: false,
        content,
      });
    };
    expect(
      (await inbox.receive(direct("Review the private pipeline"))).body.outcome,
    ).toBe("accepted");
    const first = await inbox.nextExecution();
    const privateReply = "The private pipeline has three failing stages.";
    await inbox.finish(first, privateReply);
    await inbox.setDefaultModel("claude-fable-5-1");

    expect(
      (await inbox.receive(direct("Summarize the next steps"))).body.outcome,
    ).toBe("accepted");
    const second = await inbox.nextExecution();
    const [metadata, run] = await Promise.all([
      createChatFilesBddApi(context).readThreadMetadata(
        inbox.linked.actor,
        threadIdOf(first),
      ),
      runs.readRun(inbox.linked.actor, second.runId),
    ]);
    await completeDiscordRun(second);

    expect(threadIdOf(second)).toBe(threadIdOf(first));
    expect(metadata).toMatchObject({ selectedModel: "claude-opus-5-5" });
    expect(run).toMatchObject({ source: { model: "claude-opus-5-5" } });
    expect(second.prompt).toContain("Summarize the next steps");
    expect(
      `${second.prompt}\n${second.appendSystemPrompt ?? ""}`,
    ).not.toContain(privateReply);
  },
);

test(
  "discord-ingress-049 waits a Web GPT Astra Fast send behind the busy DM and starts it on that model",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await modelDefaultInbox();
    const actor = inbox.linked.actor;
    const direct = inbox.message({
      channelId: inbox.provider.dmChannelId,
      guild: false,
      content: "Draft the release checklist",
    });
    async function authorizeCodex() {
      mockCodexDeviceAuthProvider();
      const auth = createAuthDeviceApiActions(context);
      const started = await auth.requestCodexStart(actor, "personal", [200], {
        mode: "add",
      });
      if (started.status !== 200) {
        throw new Error("Expected a public Codex device authorization");
      }
      await auth.requestCodexComplete(actor, started.body.sessionToken, [200]);
    }
    const preference = setupApp({ context, routes: userModelPreferenceRoutes })(
      userModelPreferenceContract,
    );
    async function readDefault() {
      createRouteMocks(context).clerk.session(
        inbox.linked.userId,
        inbox.linked.orgId,
        "org:admin",
      );
      return (
        await accept(
          preference.get({
            headers: { authorization: "Bearer clerk-session" },
          }),
          [200],
        )
      ).body;
    }
    await authorizeCodex();
    expect((await inbox.receive(direct)).body.outcome).toBe("accepted");
    const busy = await inbox.nextExecution();
    const threadId = threadIdOf(busy);
    const prior = await readDefault();

    const chat = createChatFilesBddApi(context);
    const sent = await chat.requestSendEvent(
      actor,
      {
        threadId,
        prompt: "Check the rollback steps too",
        model: "gpt-6-astra",
        runOptions: { codexServiceTier: "fast" },
      },
      [201],
    );
    if (sent.status !== 201) {
      throw new Error("Expected the Web send to be accepted");
    }
    const [waiting, metadata, defaults] = await Promise.all([
      chat.listThreadEvents(actor, threadId),
      chat.readThreadMetadata(actor, threadId),
      readDefault(),
    ]);
    await completeDiscordRun(busy);
    const next = await inbox.nextExecution();
    const launched = await runs.readRun(actor, next.runId);
    await createWebhookCallbackApi(context).requestAgentComplete(
      {
        runId: next.runId,
        exitCode: 0,
        completion: {
          cliAgentType: "codex",
          cliAgentSessionId: `discord-codex-${next.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${next.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();

    expect(sent.body.threadId).toBe(threadId);
    expect(
      waiting.events
        .filter((event) => {
          return (
            event.eventType === "input.prompt" &&
            JSON.stringify(event).includes("Check the rollback steps too")
          );
        })
        .map(({ runId }) => {
          return runId;
        }),
    ).toStrictEqual([undefined]);
    expect(metadata).toMatchObject({
      selectedModel: "gpt-6-astra",
      serviceTier: "priority",
    });
    // The Web send changes this chat only; the member default stays as it was.
    expect(defaults).toMatchObject({
      selectedModel: prior.selectedModel,
      serviceTier: prior.serviceTier,
    });
    expect(prior).toMatchObject({ selectedModel: "claude-fable-5-1" });
    expect(threadIdOf(next)).toBe(threadId);
    expect(next.prompt).toBe("Check the rollback steps too");
    expect(executionEnvironment(next)).toMatchObject({
      OKOU_CODEX_SERVICE_TIER: "fast",
    });
    expect(next.cliAgentType).toBe("codex");
    expect(launched).toMatchObject({ source: { model: "gpt-6-astra" } });
  },
);

test(
  "discord-ingress-048 changes the existing DM to GPT Astra Fast without changing the member default",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await modelDefaultInbox();
    const actor = inbox.linked.actor;
    const direct = (content: string) => {
      return inbox.message({
        channelId: inbox.provider.dmChannelId,
        guild: false,
        content,
      });
    };
    async function authorizeCodex() {
      mockCodexDeviceAuthProvider();
      const auth = createAuthDeviceApiActions(context);
      const started = await auth.requestCodexStart(actor, "personal", [200], {
        mode: "add",
      });
      if (started.status !== 200) {
        throw new Error("Expected a public Codex device authorization");
      }
      await auth.requestCodexComplete(actor, started.body.sessionToken, [200]);
    }
    const preference = setupApp({ context, routes: userModelPreferenceRoutes })(
      userModelPreferenceContract,
    );
    async function readDefault() {
      createRouteMocks(context).clerk.session(
        inbox.linked.userId,
        inbox.linked.orgId,
        "org:admin",
      );
      return (
        await accept(
          preference.get({
            headers: { authorization: "Bearer clerk-session" },
          }),
          [200],
        )
      ).body;
    }
    expect(
      (await inbox.receive(direct("Draft the release checklist"))).body.outcome,
    ).toBe("accepted");
    const first = await inbox.nextExecution();
    const threadId = threadIdOf(first);
    await Promise.all([completeDiscordRun(first), authorizeCodex()]);
    const prior = await readDefault();

    const chat = createChatFilesBddApi(context);
    await chat.updateThreadModelSelection(actor, threadId, "gpt-6-astra", {
      codexServiceTier: "fast",
    });
    const followUp = direct("Check the rollback steps too");
    expect((await inbox.receive(followUp)).body.outcome).toBe("accepted");
    const next = await inbox.nextExecution();
    const [metadata, listing, defaults, run] = await Promise.all([
      chat.readThreadMetadata(actor, threadId),
      discordChatThreads(context, inbox.linked),
      readDefault(),
      runs.readRun(actor, next.runId),
    ]);
    await createWebhookCallbackApi(context).requestAgentComplete(
      {
        runId: next.runId,
        exitCode: 0,
        completion: {
          cliAgentType: "codex",
          cliAgentSessionId: `discord-codex-${next.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${next.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();

    expect(threadIdOf(next)).toBe(threadId);
    expect(next.prompt).toBe("Check the rollback steps too");
    expect(next.cliAgentType).toBe("codex");
    expect(executionEnvironment(next)).toMatchObject({
      OKOU_CODEX_SERVICE_TIER: "fast",
    });
    expect(run).toMatchObject({ source: { model: "gpt-6-astra" } });
    expect(metadata).toMatchObject({
      selectedModel: "gpt-6-astra",
      serviceTier: "priority",
    });
    expect(
      listing.find(({ id }) => {
        return id === threadId;
      }),
    ).toMatchObject({ selectedModel: "gpt-6-astra", serviceTier: "priority" });
    expect(defaults).toStrictEqual(prior);
    expect(prior).toMatchObject({ selectedModel: "claude-fable-5-1" });
  },
);

test(
  "internal-callbacks-discord-004 delivers the next DM reply once to the moved physical channel",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await discordInbox({ skipCursor: true });
    const callbacks = createWebhookCallbackApi(context);
    const oldDmChannelId = inbox.provider.dmChannelId;

    const firstPrompt = inbox.message({
      channelId: oldDmChannelId,
      content: "Summarize the onboarding status",
      guild: false,
    });
    expect((await inbox.receive(firstPrompt)).body.outcome).toBe("accepted");
    const firstRun = await inbox.nextExecution();
    const threadId = executionEnvironment(firstRun).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected the initial Discord DM Run's Okou thread");
    }

    const firstHeaders = { authorization: `Bearer ${firstRun.sandboxToken}` };
    const firstAnswer = "Onboarding checklist is complete.";
    await callbacks.requestAgentEvents(
      {
        runId: firstRun.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 1,
            message: { content: [{ type: "text", text: firstAnswer }] },
          },
        ],
      },
      firstHeaders,
      [200],
    );
    await callbacks.requestAgentComplete(
      {
        runId: firstRun.runId,
        exitCode: 0,
        lastEventSequence: 1,
        completion: {
          cliAgentType: "claude-code",
          cliAgentSessionId: `discord-moved-dm-${firstRun.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      firstHeaders,
      [200],
    );
    await flushWaitUntilForTest();

    const newDmChannelId = uniqueDiscordSnowflake();
    inbox.provider.channels.delete(oldDmChannelId);
    inbox.provider.channels.set(newDmChannelId, {
      id: newDmChannelId,
      type: 1,
      recipients: [{ id: inbox.linked.discordUserId, username: "member" }],
    });

    const secondPrompt = inbox.message({
      channelId: newDmChannelId,
      content: "Share the next milestone date",
      guild: false,
    });
    expect((await inbox.receive(secondPrompt)).body.outcome).toBe("accepted");
    const secondRun = await inbox.nextExecution();
    expect(executionEnvironment(secondRun).OKOU_CHAT_THREAD_ID).toBe(threadId);
    expect(secondRun.runId).not.toBe(firstRun.runId);
    expect(secondRun.prompt).toBe("Share the next milestone date");

    const secondHeaders = { authorization: `Bearer ${secondRun.sandboxToken}` };
    const secondAnswer = "Next milestone is Friday.";
    await callbacks.requestAgentEvents(
      {
        runId: secondRun.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 1,
            message: { content: [{ type: "text", text: secondAnswer }] },
          },
        ],
      },
      secondHeaders,
      [200],
    );
    const completionBody = {
      runId: secondRun.runId,
      exitCode: 0,
      lastEventSequence: 1,
      completion: {
        cliAgentType: "claude-code" as const,
        cliAgentSessionId: `discord-moved-dm-${secondRun.runId}`,
        cliAgentSessionHistoryDisposition: "native_only" as const,
      },
    };
    await callbacks.requestAgentComplete(completionBody, secondHeaders, [200]);
    await flushWaitUntilForTest();

    expect(inbox.provider.sentMessages).toStrictEqual([
      expect.objectContaining({
        channel_id: oldDmChannelId,
        content: expect.stringContaining(firstAnswer),
      }),
      expect.objectContaining({
        channel_id: newDmChannelId,
        content: expect.stringContaining(secondAnswer),
      }),
    ]);
  },
);
